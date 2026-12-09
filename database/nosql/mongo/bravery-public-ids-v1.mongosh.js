// Replaces legacy string IDs in bravery_build with ObjectIds and preserves
// generated-build identity in generationKey.
{
    const builds = db.getCollection("bravery_build");
    const submissions = db.getCollectionNames().includes("bravery_troll_submission")
        ? db.getCollection("bravery_troll_submission")
        : null;
    const legacyFilter = {$expr: {$ne: [{$type: "$_id"}, "objectId"]}};
    let migratedCount = 0;
    const cursor = builds.find(legacyFilter).batchSize(250);

    while (cursor.hasNext()) {
        const legacy = cursor.next();
        const legacyId = String(legacy._id);
        const troll = legacy.kind === "TROLL";
        let migrated;
        if (troll) {
            migrated = builds.findOne({_id: {$type: "objectId"}, migrationSourceId: legacyId});
            if (migrated === null && legacy.reviewId !== null && legacy.reviewId !== undefined) {
                migrated = builds.findOne({kind: "TROLL", reviewId: legacy.reviewId, _id: {$type: "objectId"}});
            }
        } else {
            migrated = builds.findOne({_id: {$type: "objectId"}, generationKey: legacyId});
        }

        let replacement = migrated;
        if (replacement === null) {
            replacement = {...legacy, _id: new ObjectId()};
            if (troll) replacement.migrationSourceId = legacyId;
            else replacement.generationKey = legacyId;
            builds.insertOne(replacement);
        }

        if (troll && submissions !== null && legacy.reviewId !== null && legacy.reviewId !== undefined) {
            submissions.updateMany(
                {"build.id": legacyId},
                {$set: {"build.id": replacement._id.toHexString()}}
            );
        }

        builds.deleteOne({_id: legacy._id});
        migratedCount++;
        print(`Bravery IDs ${migratedCount}: ${legacyId} -> ${replacement._id.toHexString()}`);
    }

    const remaining = builds.countDocuments(legacyFilter);
    if (remaining !== 0) {
        throw new Error(`Bravery ID migration left ${remaining} non-ObjectId _id values`);
    }

    if (submissions !== null) {
        const submissionCursor = submissions.find({"build.id": {$type: "string"}}).batchSize(250);
        while (submissionCursor.hasNext()) {
            const submission = submissionCursor.next();
            const oldId = submission.build == null ? null : submission.build.id;
            if (oldId === null || /^[0-9a-fA-F]{24}$/.test(oldId)) continue;

            const published = submission.build.reviewId == null
                ? null
                : builds.findOne({kind: "TROLL", reviewId: submission.build.reviewId, _id: {$type: "objectId"}});
            const id = published === null ? new ObjectId().toHexString() : published._id.toHexString();
            submissions.updateOne(
                {_id: submission._id, "build.id": oldId},
                {$set: {"build.id": id}}
            );
        }
    }

    builds.updateMany({migrationSourceId: {$exists: true}}, {$unset: {migrationSourceId: ""}});
    builds.createIndex(
        {generationKey: 1},
        {
            name: "bravery_generation_key_unique",
            unique: true,
            partialFilterExpression: {generationKey: {$type: "string"}}
        }
    );

    printjson({
        database: db.getName(),
        convertedLegacyIds: migratedCount,
        remainingNonObjectIds: builds.countDocuments(legacyFilter),
        generatedBuilds: builds.countDocuments({generationKey: {$type: "string"}}),
        trollBuilds: builds.countDocuments({kind: "TROLL"})
    });
}
