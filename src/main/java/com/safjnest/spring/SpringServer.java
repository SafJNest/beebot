package com.safjnest.spring;

import java.io.File;
import java.util.List;
import java.util.Set;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.Context;
import org.apache.catalina.connector.Connector;
import org.apache.coyote.AbstractProtocol;
import org.apache.catalina.Wrapper;
import org.springframework.http.server.ServletServerHttpRequest;
import org.apache.catalina.startup.Tomcat;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.NoHandlerFoundException;

import com.safjnest.bot.cache.managers.SoundCache;
import com.safjnest.config.Settings;
import com.safjnest.discord.auth.DiscordAuthService;
import com.safjnest.observability.Observability;
import com.safjnest.observability.metrics.HttpObservationFilter;
import com.safjnest.spring.config.AuthFilter;
import com.safjnest.spring.config.LolApiConfig;
import com.safjnest.spring.config.LolBearerAuthFilter;
import com.safjnest.spring.mcp.IodidMcpServlet;

import org.apache.tomcat.util.descriptor.web.FilterDef;
import org.apache.tomcat.util.descriptor.web.FilterMap;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

public class SpringServer {

    private static final String CONTEXT_PATH = "";
    private static final String SERVLET_NAME = "dispatcher";
    private static final String SERVLET_MAPPING = "/";
    private static final String LOL_API_MAPPING = "/api/lol/*";
    private static final int LOAD_ON_STARTUP = 1;
    private static final long MAX_UPLOAD_BYTES = 25L * 1024 * 1024;
    private static final long MULTIPART_OVERHEAD_BYTES = 64L * 1024;

    private final Tomcat tomcat;

    private SpringServer(Tomcat tomcat) {
        this.tomcat = tomcat;
    }

    public static SpringServer start(Settings.Api api) throws Exception {
        Settings.Discord discord = api.discord();
        DiscordAuthService auth = discord == null ? new DiscordAuthService()
            : new DiscordAuthService(discord.clientId(), discord.clientSecret(), discord.encryptionKey());
        SoundCache.getInstance().setCdnUrl(api.cdnUrl());

        Tomcat tomcat = new Tomcat();
        tomcat.setPort(api.port());
        tomcat.getConnector();

        Context context = tomcat.addContext(CONTEXT_PATH, new File(".").getAbsolutePath());
        MeterRegistry registry = Observability.enabled() ? Observability.registry() : null;
        if (registry != null)
            registerObservation(context, registry, tomcat.getConnector());
        registerFilter(context, "beebotAuth", "/*", new AuthFilter(auth::authenticate));
        registerFilter(context, "lolCors", LOL_API_MAPPING, lolCors());
        registerFilter(context, "lolBearerAuth", LOL_API_MAPPING, new LolBearerAuthFilter(api.lolBearerToken()));
        registerDispatcher(context, auth, api);
        Wrapper mcp = Tomcat.addServlet(context, "iodidMcp", new IodidMcpServlet(registry));
        mcp.setLoadOnStartup(LOAD_ON_STARTUP);
        context.addServletMappingDecoded("/mcp", "iodidMcp");

        tomcat.start();
        return new SpringServer(tomcat);
    }

    public void stop() throws Exception {
        tomcat.stop();
        tomcat.destroy();
    }

    static void registerObservation(Context context, MeterRegistry registry, Connector connector) {
        HttpObservationFilter observations = new HttpObservationFilter(registry);
        registerFilter(context, "httpObservation", "/*", observations);
        context.addServletContainerInitializer((classes, servletContext) -> servletContext.addListener(observations), Set.of());
        if (connector.getProtocolHandler() instanceof AbstractProtocol<?> protocol)
            Gauge.builder("beebot.http.connections", protocol, AbstractProtocol::getConnectionCount).register(registry);
    }

    static void registerFilter(Context context, String name, String urlPattern, Filter filter) {
        FilterDef definition = new FilterDef();
        definition.setFilterName(name);
        definition.setFilter(filter);
        definition.setAsyncSupported("true");
        context.addFilterDef(definition);

        FilterMap mapping = new FilterMap();
        mapping.setFilterName(name);
        mapping.addURLPattern(urlPattern);
        for (DispatcherType dispatcher : DispatcherType.values())
            mapping.setDispatcher(dispatcher.name());

        context.addFilterMap(mapping);
    }

    static CorsFilter lolCors() {
        CorsConfiguration cors = new CorsConfiguration();
        cors.setAllowedOrigins(List.of("*"));
        cors.setAllowedMethods(List.of("GET", "POST", "OPTIONS"));
        cors.setAllowedHeaders(List.of("*"));
        cors.setExposedHeaders(List.of("Retry-After"));
        cors.setMaxAge(1800L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", cors);

        return new CorsFilter(source);
    }

    private static void registerDispatcher(Context context, DiscordAuthService auth, Settings.Api api) {
        AnnotationConfigWebApplicationContext applicationContext = new AnnotationConfigWebApplicationContext();
        applicationContext.addBeanFactoryPostProcessor(factory -> {
            factory.registerSingleton("discordAuthService", auth);
            factory.registerSingleton("apiSettings", api);
        });
        applicationContext.register(LolApiConfig.class);

        DispatcherServlet dispatcherServlet = new ApiDispatcherServlet(applicationContext);
        Wrapper servlet = Tomcat.addServlet(context, SERVLET_NAME, dispatcherServlet);
        servlet.setLoadOnStartup(LOAD_ON_STARTUP);
        servlet.setAsyncSupported(true);
        servlet.setMultipartConfigElement(new MultipartConfigElement("", MAX_UPLOAD_BYTES,
            MAX_UPLOAD_BYTES + MULTIPART_OVERHEAD_BYTES, 0));

        context.addServletMappingDecoded(SERVLET_MAPPING, SERVLET_NAME);
    }

    private static final class ApiDispatcherServlet extends DispatcherServlet {

        private ApiDispatcherServlet(AnnotationConfigWebApplicationContext applicationContext) {
            super(applicationContext);
        }

        @Override
        protected void noHandlerFound(HttpServletRequest request, HttpServletResponse response) throws Exception {
            throw new NoHandlerFoundException(
                request.getMethod(),
                request.getRequestURI(),
                new ServletServerHttpRequest(request).getHeaders()
            );
        }
    }
}
