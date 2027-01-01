# App-specific keep rules go here. Default Android optimized rules are applied in Gradle.
# Keep reflection- or JNI-accessed APIs here after release instrumentation tests.

# Preserve checked JNI names for the optional Rust implementation.
-keep class com.pcl.app.NativeApp { *; }

# Signed test-only instrumentation invokes the same production dial search entry point.
-keep,allowoptimization class com.pcl.app.DialSearch {
    public <init>(java.util.List,boolean);
    public java.util.List find(java.lang.String,int);
    public boolean getLastUsedNative();
}
-keep,allowoptimization class com.pcl.app.Contact {
    public <init>(java.lang.String,java.lang.String);
    public java.lang.String getNumber();
}

# Signed instrumentation invokes the exact outbound snapshot serializer.
-keep class com.pcl.app.ContactPayload {
    public static final com.pcl.app.ContactPayload INSTANCE;
    public java.util.List chunks(java.util.List,int,boolean,java.lang.Runnable);
}

# Signed isolated fixture calls the same production session reducers.
-keep class com.pcl.app.ContactReceiveSnapshot { *; }
-keep class com.pcl.app.ContactReceiveSnapshot$Completed { *; }
-keep class com.pcl.app.RemoteRingDeadline { *; }
-keep class com.pcl.app.SimCallRecoveryGuard { *; }

# Shizuku instantiates the non-daemon PCM user service by class name.
-keep class com.pcl.app.CellularAudioUserService { *; }
