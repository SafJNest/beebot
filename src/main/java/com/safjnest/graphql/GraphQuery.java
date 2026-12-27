package com.safjnest.graphql;

import java.util.List;

import com.netflix.graphql.dgs.client.codegen.BaseProjectionNode;
import com.netflix.graphql.dgs.client.codegen.BaseSubProjectionNode;
import com.netflix.graphql.dgs.client.codegen.GraphQLQuery;
import com.netflix.graphql.dgs.client.codegen.GraphQLQueryRequest;

import graphql.language.Argument;
import graphql.language.AstPrinter;
import graphql.language.AstTransformer;
import graphql.language.Document;
import graphql.language.Node;
import graphql.language.NodeVisitorStub;
import graphql.language.NullValue;
import graphql.parser.Parser;
import graphql.util.TraversalControl;
import graphql.util.TraverserContext;
import graphql.util.TreeTransformerUtil;

public record GraphQuery<T>(String name, String field, String text, Class<?> type, boolean list, boolean mutation) {

    private static final AstTransformer transformer = new AstTransformer();

    public static <T> GraphQuery<T> of(GraphQLQuery query, BaseProjectionNode selection, Class<T> type) {
        return create(query, selection, type, false);
    }

    public static <T> GraphQuery<List<T>> ofList(GraphQLQuery query, BaseProjectionNode selection, Class<T> type) {
        return create(query, selection, type, true);
    }

    // ============================================================================

    private static <T> GraphQuery<T> create(GraphQLQuery query, BaseProjectionNode selection, Class<?> type, boolean list) {
        String text = new GraphQLQueryRequest(query, root(selection)).serialize();
        String name = query.getName() == null ? query.getOperationName() : query.getName();

        return new GraphQuery<>(name, query.getOperationName(), withoutNullArguments(text), type, list,
            "mutation".equals(query.getOperationType()));
    }

    private static BaseProjectionNode root(BaseProjectionNode selection) {
        if (selection instanceof BaseSubProjectionNode<?, ?> nested && nested.getRoot() instanceof BaseProjectionNode root)
            return root;

        return selection;
    }

    /** The generated client writes an omitted argument as null, which replaces the default of the schema. */
    private static String withoutNullArguments(String text) {
        Node<?> document = transformer.transform(Parser.parse(text), new NodeVisitorStub() {
            @Override
            @SuppressWarnings("rawtypes")
            public TraversalControl visitArgument(Argument argument, TraverserContext<Node> context) {
                if (argument.getValue() instanceof NullValue)
                    return TreeTransformerUtil.deleteNode(context);

                return TraversalControl.CONTINUE;
            }
        });

        return AstPrinter.printAstCompact((Document) document);
    }
}
