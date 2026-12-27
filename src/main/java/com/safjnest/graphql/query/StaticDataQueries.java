package com.safjnest.graphql.query;

import java.util.List;

import com.safjnest.graphql.GraphQuery;
import com.safjnest.graphql.generated.client.AugmentGraphQLQuery;
import com.safjnest.graphql.generated.client.AugmentProjectionRoot;
import com.safjnest.graphql.generated.client.AugmentsGraphQLQuery;
import com.safjnest.graphql.generated.client.AugmentsProjectionRoot;
import com.safjnest.graphql.generated.client.ItemGraphQLQuery;
import com.safjnest.graphql.generated.client.ItemProjectionRoot;
import com.safjnest.graphql.generated.client.ItemsGraphQLQuery;
import com.safjnest.graphql.generated.client.ItemsProjectionRoot;
import com.safjnest.graphql.generated.client.RunesGraphQLQuery;
import com.safjnest.graphql.generated.client.RunesProjectionRoot;
import com.safjnest.graphql.generated.client.SummonerSpellsGraphQLQuery;
import com.safjnest.graphql.generated.client.SummonerSpellsProjectionRoot;
import com.safjnest.graphql.generated.types.Augment;
import com.safjnest.graphql.generated.types.Item;
import com.safjnest.graphql.generated.types.Rune;
import com.safjnest.graphql.generated.types.SummonerSpell;

public final class StaticDataQueries {

    private StaticDataQueries() {}

    public static GraphQuery<Item> item(int id, String patch) {
        ItemProjectionRoot<?, ?> item = new ItemProjectionRoot<>();
        item.id().name().description().image().stats().tags().maps().purchasable();
        item.gold().total().base().sell();
        item.buildsFrom().id().name();
        item.buildsInto().id().name();

        return GraphQuery.of(ItemGraphQLQuery.newRequest().queryName("BotItem").id(id).patch(patch).build(), item, Item.class);
    }

    public static GraphQuery<List<Item>> items(String patch, int offset, int limit) {
        ItemsProjectionRoot<?, ?> item = new ItemsProjectionRoot<>();
        item.id().name().image().tags().maps().purchasable();
        item.gold().total().base().sell();

        return GraphQuery.ofList(
            ItemsGraphQLQuery.newRequest().queryName("BotItems").patch(patch).offset(offset).limit(limit).build(),
            item, Item.class);
    }

    public static GraphQuery<Augment> augment(int id, String patch) {
        AugmentProjectionRoot<?, ?> augment = new AugmentProjectionRoot<>();
        augment.id().name().description().image().rarity();

        return GraphQuery.of(AugmentGraphQLQuery.newRequest().queryName("BotAugment").id(id).patch(patch).build(),
            augment, Augment.class);
    }

    public static GraphQuery<List<Augment>> augments(String patch, int offset, int limit) {
        AugmentsProjectionRoot<?, ?> augment = new AugmentsProjectionRoot<>();
        augment.id().name().image().rarity();

        return GraphQuery.ofList(
            AugmentsGraphQLQuery.newRequest().queryName("BotAugments").patch(patch).offset(offset).limit(limit).build(),
            augment, Augment.class);
    }

    public static GraphQuery<List<Rune>> runes(String patch, int offset, int limit) {
        RunesProjectionRoot<?, ?> rune = new RunesProjectionRoot<>();
        rune.id().name().description().image();
        rune.path().id().name();

        return GraphQuery.ofList(
            RunesGraphQLQuery.newRequest().queryName("BotRunes").patch(patch).offset(offset).limit(limit).build(),
            rune, Rune.class);
    }

    public static GraphQuery<List<SummonerSpell>> summonerSpells(String patch, int offset, int limit) {
        SummonerSpellsProjectionRoot<?, ?> spell = new SummonerSpellsProjectionRoot<>();
        spell.id().name().description().image().cooldown();

        return GraphQuery.ofList(
            SummonerSpellsGraphQLQuery.newRequest().queryName("BotSummonerSpells").patch(patch).offset(offset).limit(limit).build(),
            spell, SummonerSpell.class);
    }
}
