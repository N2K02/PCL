package com.pcl.app.nativeverify;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.os.Bundle;
import android.util.Log;

/** Isolated test APK: no product classes, libraries or third-party runner. */
public final class NativeProbe extends Instrumentation {
    private Bundle args;
    private static final String TARGET="com.pcl.app";
    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments); args=arguments; start();
    }
    private static void check(boolean ok,String reason){if(!ok)throw new AssertionError(reason);}
    @Override public void onStart(){
        Bundle result=new Bundle();
        try {
            Context target=getTargetContext();
            check(TARGET.equals(target.getPackageName()),"target package");
            check(!target.getPackageName().equals(getContext().getPackageName()),"separate probe");
            check(!target.getApplicationInfo().sourceDir.equals(getContext().getApplicationInfo().sourceDir),"separate APKs");
            check((target.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE)==0,"minified nondebuggable target");
            PackageInfo info=target.getPackageManager().getPackageInfo(TARGET,0);
            check(info.versionName.equals(args.getString("expectedVersionName")),"target version name");
            check(Long.toString(info.getLongVersionCode()).equals(args.getString("expectedVersionCode")),"target version code");
            ClassLoader loader=target.getClassLoader();
            Class<?> bridge=Class.forName(TARGET+".NativeApp",true,loader);
            check(bridge.getClassLoader()==loader,"target classloader");
            check(bridge.getField("AVAILABLE").getBoolean(null),"actual native library unavailable");
            verify(bridge);
            // Call the actual production DialSearch class from the signed target.
            Class<?> contactClass=Class.forName(TARGET+".Contact",true,loader);
            Class<?> searchClass=Class.forName(TARGET+".DialSearch",true,loader);
            java.util.ArrayList<Object> contacts=new java.util.ArrayList<>();
            var contact=contactClass.getConstructor(String.class,String.class);
            contacts.add(contact.newInstance("Other","00562"));
            contacts.add(contact.newInstance("Jö An","123"));
            contacts.add(contact.newInstance("Joan","123"));
            contacts.add(contact.newInstance("Joan","456"));
            for(int i=0;i<100;i++)contacts.add(contact.newInstance("Synthetic","8000"+i));
            Object search=searchClass.getConstructor(java.util.List.class,boolean.class).newInstance(contacts,true);
            java.util.List<?> matches=(java.util.List<?>)searchClass.getMethod("find",String.class,int.class).invoke(search,"562",2);
            check((Boolean)searchClass.getMethod("getLastUsedNative").invoke(search),"actual dial search did not call Rust");
            check(matches.size()==2 && contactClass.getMethod("getNumber").invoke(matches.get(0)).equals("123")
                && contactClass.getMethod("getNumber").invoke(matches.get(1)).equals("456"),"dial T9 priority/Unicode/dedup");
            Log.i("N2K02-NativeSmoke","Verified production Rust dial search");
            // The new updater depends on regular NetworkCore. Exercise the actual
            // target classloader's native planner rather than a Kotlin fallback.
            Class<?> core=Class.forName("dev.n2k02.networkcore.RustCore",true,loader);
            check(core.getClassLoader()==loader,"NetworkCore target classloader");
            Object singleton=core.getField("INSTANCE").get(null);
            check(Boolean.TRUE.equals(core.getMethod("getAvailable").invoke(singleton)),"NetworkCore native unavailable");
            long[] plan=(long[])core.getMethod("plan",long.class,int.class,long.class).invoke(null,11L,3,1L);
            check(java.util.Arrays.equals(plan,new long[]{0L,4L,4L,8L,8L,11L}),"NetworkCore actual native range planner");
            Log.i("N2K02-NativeSmoke","Verified transitive NetworkCore native planner");
            Log.i("N2K02-NativeSmoke","Native kernel loaded and validated");
            result.putString("stream","\nNATIVE_ASSERTIONS_PASSED\n");
            finish(Activity.RESULT_OK,result);
        } catch(Throwable failure){
            Log.e("N2K02-NativeSmoke","Native smoke failed",failure);
            result.putString("stream",Log.getStackTraceString(failure));
            finish(Activity.RESULT_CANCELED,result);
        }
    }
    private static void verify(Class<?> bridge) throws Exception {
        String sample="fake\t123\nignored\tfoo\nfake\t\t7\n".repeat(1000);
        java.lang.reflect.Method m=bridge.getMethod("countContacts",String.class);
        check(((Integer)m.invoke(null,sample))==2000,"ASCII contact count");
        check(((Integer)m.invoke(null,"fake\t١"))==-1,"Unicode fallback");
        java.lang.reflect.Method rows=bridge.getMethod("contactRows",String.class);
        int[] offsets=(int[])rows.invoke(null,sample);
        check(offsets.length==6000 && java.util.Arrays.equals(java.util.Arrays.copyOfRange(offsets,0,3),new int[]{0,4,8}),"ASCII contact row offsets");
        check(rows.invoke(null,"fake\t١")==null,"Unicode framing fallback");
        check(rows.invoke(null,"\t1\n".repeat(100001))==null,"bounded native row count");
        Log.i("N2K02-NativeSmoke","Verified native contact snapshot framing");
        java.lang.reflect.Method predict=bridge.getMethod("predictScores",double[].class,int[].class,int[].class,double[].class);
        double[] scores=new double[2];
        check(Boolean.TRUE.equals(predict.invoke(null,new double[]{0,0,1,0,1,0,0,1,2,0},new int[]{1,2},new int[]{0,1},scores)),"predict model native");
        check(Math.abs(scores[0]-.3)<1e-12&&Math.abs(scores[1]-5.2)<1e-12,"predict model scores");
    }
}
