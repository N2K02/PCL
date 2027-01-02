package com.pcl.app;

/** Optional native implementation; callers retain their checked Kotlin fallback. */
public final class NativeApp {
    private NativeApp() {}
    public static final boolean AVAILABLE;
    static { boolean ok; try { System.loadLibrary("n2k02_app_native"); ok = true; }
        catch (LinkageError | SecurityException e) { ok = false; } AVAILABLE = ok; }
    static native long voiceStreamNew(long lease);
    static native void voiceStreamClose(long handle);
    static native int voiceStreamEncode(long handle, short[] pcm, byte[] output);
    static native boolean voiceStreamPush(long handle, byte[] packet);
    static native int voiceStreamRender(long handle, short[] output);
    static native long[] advancedSnapshot(String revision, String body);
    static native int advancedPolicy(int op, int state, int caps, int eligible, int argument);
    static native boolean voiceTone(short[] output);
    static native boolean voiceLoopback(short[] input, short[] output, float[] metrics);
    static native long newSecureSession(byte[] secret, boolean initiator);
    static native int secureStep(long handle, int op, byte[] input, byte[] output);
    static native void closeSecureSession(long handle);
    public static native long linkPolicy(int op, long a, long b, long c, long d);
    public static native int callPolicy(int op, int a, int b, int flags, long start, long now, long window);
    public static native long receiveState(long state, int op, long arg);
    public static native int contactHashFormat(String value);
    public static native long ringState(int op, long confirmed, long max, long now, int refresh, long response, long pending);
    public static native int recoveryState(int awaiting, int idle);
    public static native int countContacts(String value);
    public static native int[] contactRows(String value);
    public static native int chunkContacts(String raw, int[] ends, char[] out, int[] chunkEnds, int maxChars);
    public static native int searchDial(java.nio.ByteBuffer text, java.nio.ByteBuffer ends, String query, int limit, int[] out);
    public static native boolean predictScores(double[] features, int[] ends, int[] newest, double[] out);
}
