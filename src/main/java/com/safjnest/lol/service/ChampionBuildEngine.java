package com.safjnest.lol.service;

import java.util.List;

import org.bson.Document;

import com.safjnest.lol.champion.ChampionBuildData;
import com.safjnest.lol.model.ChampionBuildSnapshot;
import com.safjnest.lol.model.Filter;

final class ChampionBuildEngine {

    private final Filter filter;
    private final BuildCoreStats cores = new BuildCoreStats();

    ChampionBuildEngine(Filter filter) {
        this.filter = filter;
    }

    boolean accept(ChampionBuildData.Game game) {
        if (game == null || game.signature().core().size() != 2) {
            return false;
        }

        cores.accept(game);
        return true;
    }

    List<Document> state() {
        return ChampionAccumulatorState.write(cores::write);
    }

    static ChampionBuildEngine restore(Filter filter, List<Document> parts) {
        return ChampionAccumulatorState.read(parts, input -> {
            ChampionBuildEngine engine = new ChampionBuildEngine(filter);
            engine.cores.read(input);
            return engine;
        });
    }

    ChampionBuildSnapshot finish() {
        return cores.snapshot(filter);
    }

    void clear() {
        cores.clear();
    }
}
