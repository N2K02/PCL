package com.pcl.app;

/** Optional native implementation; callers retain their checked Kotlin fallback. */
public final class NativeApp {
    private NativeApp() {}
    public static final boolean AVAILABLE;
    static { boolean ok; try { System.loadLibrary("n2k02_app_native"); ok = true; }
        catch (LinkageError | SecurityException e) { ok = false; } AVAILABLE = ok; }
    public static native int countContacts(String value);
    public static native int[] contactRows(String value);
    public static native int chunkContacts(String raw, int[] ends, char[] out, int[] chunkEnds, int maxChars);
    public static native int searchDial(java.nio.ByteBuffer text, java.nio.ByteBuffer ends, String query, int limit, int[] out);
    public static native boolean predictScores(double[] features, int[] ends, int[] newest, double[] out);
}
