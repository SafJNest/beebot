// Bravery troll builds in bravery_build and the community submissions waiting for review.
{
    const indexes = [
        ["bravery_build", [
            [{kind: 1, championId: 1}, {name: "bravery_troll_champion", partialFilterExpression: {kind: "TROLL"}}],
            [{kind: 1, status: 1, updatedAt: -1, _id: 1}, {name: "bravery_troll_status_updated", partialFilterExpression: {kind: "TROLL"}}],
            [{kind: 1, roles: 1, updatedAt: -1}, {name: "bravery_troll_roles_updated", partialFilterExpression: {kind: "TROLL"}}],
            [{kind: 1, "summoner.puuid": 1, "summoner.region": 1, updatedAt: -1}, {name: "bravery_troll_summoner_updated", partialFilterExpression: {kind: "TROLL"}}]
        ]],
        ["bravery_troll_submission", [
            [{status: 1, email: 1}, {name: "bravery_troll_submission_status_email"}],
            [{fingerprint: 1, status: 1}, {name: "bravery_troll_submission_fingerprint"}]
        ]]
    ];

    for (const [collection, definitions] of indexes) {
        for (const [key, options] of definitions) {
            print(db.getCollection(collection).createIndex(key, options));
        }
    }
}
