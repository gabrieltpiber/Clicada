# What R8 can't see for itself: names that native code or saved files know. Everything else may be renamed or removed.

# The engine finds its methods by name, as Java_com_camapp_probe_render_NeutralRenderer_* in engine/android/src/lib.rs.
# It only calls back into Runnable and LongConsumer, which are Android's own, and throws nothing but Java's exceptions.
-keep class com.camapp.probe.render.NeutralRenderer {
    native <methods>;
}

# Saved by the name of their constants, and looked up by it again. A later version has to find what this one saved.
#   Look, GrainTexture, FilmBody, Optic,  Recipe.kt: recipes in the database, its backup, notes and saved UI state.
#   Aspect                                The same in Recipe.kt, and NewPhotoLook.kt: what new photos start with.
#   GrainBackend                          BackendStore.kt: how each did on this phone.
#   Stage                                 QueueDatabase.kt: a column that Room fills, and queries compare with.
#   FrameSnapshot.State                   QueueBackup.kt: the copy of the queue beside the database.
#   InspectionMode                        Loupe.kt: saved UI state.
-keep enum
    com.camapp.probe.render.Look,
    com.camapp.probe.render.GrainTexture,
    com.camapp.probe.render.FilmBody,
    com.camapp.probe.render.Optic,
    com.camapp.probe.render.Aspect,
    com.camapp.probe.render.GrainBackend,
    com.camapp.probe.queue.Stage,
    com.camapp.probe.queue.FrameSnapshot$State,
    com.camapp.probe.InspectionMode {
    public static final ** *;
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# These need no rule here:
#   QueueDatabase_Impl     Room looks it up by name, and brings a rule for every RoomDatabase.
#   DarkroomModel          Lifecycle calls its constructor by reflection, and brings a rule for that.
#   MainActivity           The manifest names it, and the Android plugin makes a rule of that.
#   Parameter, KitSheet    rememberSaveable serializes them, for the same build to read. R8 renames them alike on both
#   and CameraHold         sides, and the default rules keep the values() that reading them takes.
#   CorruptDatabase.kt     It compares the class of an exception with SQLiteException, which is Android's own.
