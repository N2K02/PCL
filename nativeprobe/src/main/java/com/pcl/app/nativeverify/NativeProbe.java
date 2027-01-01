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
            // Actual target-classloader outgoing contact snapshot entry point.
            Class<?> payload=Class.forName(TARGET+".ContactPayload",true,loader);
            Object payloadObject=payload.getField("INSTANCE").get(null);
            java.util.ArrayList<Object> outbound=new java.util.ArrayList<>();
            for(int i=0;i<150;i++)outbound.add(contact.newInstance(" Synthetic|User "+i+" "," 123"+i+" "));
            final boolean[] used={false};
            Runnable listener=()->used[0]=true;
            var chunks=payload.getMethod("chunks",java.util.List.class,int.class,boolean.class,Runnable.class);
            Object expected=chunks.invoke(payloadObject,outbound,12000,false,null);
            Object candidate=chunks.invoke(payloadObject,outbound,12000,true,listener);
            check(used[0]&&expected.equals(candidate),"actual Rust outgoing contact snapshot parity");
            Log.i("N2K02-NativeSmoke","Verified production Rust outgoing contact snapshot");
            // Production contact receive lifecycle and ring deadline reducers;
            // no contact data or live call is used, and no Bluetooth action is triggered.
            Class<?> receiver=Class.forName(TARGET+".ContactReceiveSnapshot",true,loader);
            Object rx=receiver.getConstructor(boolean.class).newInstance(true);
            var offer=receiver.getMethod("offer",String.class);
            var begin=receiver.getMethod("begin");
            var append=receiver.getMethod("append",String.class);
            var end=receiver.getMethod("end");
            String first="a".repeat(64), second="b".repeat(64);
            check((Boolean)offer.invoke(rx,first),"native valid hash format");
            begin.invoke(rx);
            check((Boolean)offer.invoke(rx,second),"native later offer");
            check((Boolean)append.invoke(rx,"synthetic\t123"),"native bounded append");
            Object completed=end.invoke(rx);
            check((Boolean)receiver.getMethod("getLastUsedNative").invoke(rx),"actual native receiver used");
            check(completed.getClass().getMethod("getHash").invoke(completed).equals(first),"receiving hash remains bound");
            check(completed.getClass().getMethod("getData").invoke(completed).equals("synthetic\t123"),"received data preserved");
            check(!(Boolean)offer.invoke(rx,"x".repeat(64)),"native invalid hash");
            begin.invoke(rx);
            check(!(Boolean)append.invoke(rx,"x".repeat(8_000_001)),"native overflow rejected");
            completed=end.invoke(rx);
            check(completed.getClass().getMethod("getData").invoke(completed)==null,"overflow data discarded");
            Class<?> deadline=Class.forName(TARGET+".RemoteRingDeadline",true,loader);
            Object ring=deadline.getConstructor(long.class,boolean.class,boolean.class).newInstance(0L,true,true);
            var confirm=deadline.getMethod("confirmQuery",Long.class,long.class,long.class);
            var expired=deadline.getMethod("expired",long.class);
            check(!(Boolean)confirm.invoke(ring,2L,1L,1000L),"unrelated ACK rejected");
            check((Boolean)confirm.invoke(ring,1L,1L,1000L),"correlated ACK extends");
            check(!(Boolean)expired.invoke(ring,3999L),"within confirmed deadline");
            check((Boolean)expired.invoke(ring,4000L),"deadline expires");
            check((Boolean)deadline.getMethod("getLastUsedNative").invoke(ring),"native ring deadline used");
            Class<?> recovery=Class.forName(TARGET+".SimCallRecoveryGuard",true,loader);
            Object guard=recovery.getConstructor(boolean.class).newInstance(true);
            recovery.getMethod("onDisconnect").invoke(guard);
            var track=recovery.getMethod("shouldTrack",String.class);
            check(!(Boolean)track.invoke(guard,"OFFHOOK"),"stale call after disconnect suppressed");
            check(!(Boolean)track.invoke(guard,"IDLE"),"first idle ends suppression without tracking");
            check((Boolean)track.invoke(guard,"RINGING"),"next call may be tracked");
            Log.i("N2K02-NativeSmoke","Verified production Rust contact receive and ring/reconnect state");
            // The new updater depends on regular NetworkCore. Exercise the actual
            // target classloader's native planner rather than a Kotlin fallback.
            Class<?> core=Class.forName("dev.n2k02.networkcore.RustCore",true,loader);
            check(core.getClassLoader()==loader,"NetworkCore target classloader");
            Object singleton=core.getField("INSTANCE").get(null);
            check(Boolean.TRUE.equals(core.getMethod("getAvailable").invoke(singleton)),"NetworkCore native unavailable");
            long[] plan=(long[])core.getMethod("plan",long.class,int.class,long.class).invoke(null,11L,3,1L);
            check(java.util.Arrays.equals(plan,new long[]{0L,4L,4L,8L,8L,11L}),"NetworkCore actual native range planner");
            Log.i("N2K02-NativeSmoke","Verified transitive NetworkCore native planner");
            // The exact shared updater AAR now includes a native JSON bounds scanner.
            // Exercise its private JNI entry in the *actual signed target*, using invented metadata.
            Class<?> scanner=Class.forName("dev.n2k02.updater.NativeMetadataScanner",true,loader);
            check(scanner.getClassLoader()==loader,"Updater target classloader");
            var scan=scanner.getDeclaredMethod("nativeScan",String.class,int.class,java.nio.ByteBuffer.class);
            scan.setAccessible(true);
            var metadata=java.nio.ByteBuffer.allocateDirect(800).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            check(((Integer)scan.invoke(null,"{\"x\":1}",0,metadata))==0,"updater object scanner");
            String feed="[ {\"x\":1}, {\"x\":2} ]";
            check(((Integer)scan.invoke(null,feed,1,metadata))==2,"updater array scanner");
            check(feed.substring(metadata.getInt(0),metadata.getInt(4)).equals("{\"x\":1}") &&
                feed.substring(metadata.getInt(8),metadata.getInt(12)).equals("{\"x\":2}"),"updater JSON span offsets");
            check(((Integer)scan.invoke(null,"[{",1,metadata))==-1,"updater malformed metadata fails closed");
            check(((Integer)scan.invoke(null,"{}",0,java.nio.ByteBuffer.allocate(800)))==-2,"updater invalid buffer rejected");
            Log.i("N2K02-NativeSmoke","Verified native updater metadata scanner");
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
        var advanced=bridge.getDeclaredMethod("advancedPolicy",int.class,int.class,int.class,int.class,int.class);
        advanced.setAccessible(true);
        check(((Integer)advanced.invoke(null,0,1,1,1,0))==49,"native active hold and DTMF");
        check(((Integer)advanced.invoke(null,0,2,17,1,0))==36,"native held swap");
        check(((Integer)advanced.invoke(null,0,1,31,0,0))==0,"native unverified account blocked");
        check(((Integer)advanced.invoke(null,2,0,0,0,35))==1,"native DTMF digit");
        check(((Integer)advanced.invoke(null,2,0,0,0,65))==0,"native DTMF invalid");
        Log.i("N2K02-NativeSmoke","Verified Rust advanced call authorization");
        var tone=bridge.getDeclaredMethod("voiceTone",short[].class);
        var loop=bridge.getDeclaredMethod("voiceLoopback",short[].class,short[].class,float[].class);
        tone.setAccessible(true);loop.setAccessible(true);
        short[] original=new short[9600],processed=new short[9600];float[] metrics=new float[7];
        check(Boolean.TRUE.equals(tone.invoke(null,(Object)original)),"native test tone");
        check(original[0]==0&&original[9599]==0,"native smooth tone edges");
        check(Boolean.TRUE.equals(loop.invoke(null,original,processed,metrics)),"native actual Opus loopback");
        check(metrics[0]>.05&&metrics[1]<.13&&metrics[3]>.01&&metrics[4]<=1&&metrics[6]>0,"native voice metrics");
        check(Boolean.FALSE.equals(loop.invoke(null,original,original,metrics)),"native PCM alias rejected");
        Log.i("N2K02-NativeSmoke","Verified Rust DSP and Opus voice loopback");
        var newSecure=bridge.getDeclaredMethod("newSecureSession",byte[].class,boolean.class);
        var secureStep=bridge.getDeclaredMethod("secureStep",long.class,int.class,byte[].class,byte[].class);
        var closeSecure=bridge.getDeclaredMethod("closeSecureSession",long.class);
        newSecure.setAccessible(true);secureStep.setAccessible(true);closeSecure.setAccessible(true);
        byte[] key=new byte[32];java.util.Arrays.fill(key,(byte)7);
        long a=(Long)newSecure.invoke(null,key,true), b=(Long)newSecure.invoke(null,key,false);
        try {
            check(a!=0&&b!=0,"native secure initialization");
            byte[] msg=new byte[48], empty=new byte[0];
            check(((Integer)secureStep.invoke(null,a,0,empty,msg))==48,"native Noise first handshake");
            check(((Integer)secureStep.invoke(null,b,1,msg,empty))==0,"native Noise authenticated initiator");
            check(((Integer)secureStep.invoke(null,b,0,empty,msg))==48,"native Noise response");
            check(((Integer)secureStep.invoke(null,a,1,msg,empty))==0,"native Noise authenticated responder");
            byte[] plain={1,2,3}, encrypted=new byte[19], recovered=new byte[3];
            check(((Integer)secureStep.invoke(null,a,2,plain,encrypted))==19,"native encrypted payload");
            check(((Integer)secureStep.invoke(null,b,3,encrypted,recovered))==3&&java.util.Arrays.equals(plain,recovered),"native authenticated decode");
            check(((Integer)secureStep.invoke(null,b,3,encrypted,recovered))==-1,"native replay rejected");
        } finally {
            if(a!=0)closeSecure.invoke(null,a);
            if(b!=0)closeSecure.invoke(null,b);
            java.util.Arrays.fill(key,(byte)0);
        }
        Log.i("N2K02-NativeSmoke","Verified Rust Noise encrypted transport");
        var link=bridge.getMethod("linkPolicy",int.class,long.class,long.class,long.class,long.class);
        check(((Long)link.invoke(null,0,24000L,0L,0L,0L))==30000L,"native bounded reconnect");
        check(((Long)link.invoke(null,1,7L,7L,100L,125L))==25L,"native correlated round trip");
        check(((Long)link.invoke(null,1,7L,8L,100L,125L))==-1L,"native stale link probe");
        check(((Long)link.invoke(null,2,1L,0L,0L,0L))==1L,"native contact batch yields");
        Log.i("N2K02-NativeSmoke","Verified Rust link scheduling and round trip policy");
        var policy=bridge.getMethod("callPolicy",int.class,int.class,int.class,int.class,long.class,long.class,long.class);
        check(((Integer)policy.invoke(null,0,1,1,0,0L,0L,0L))==1,"native ringing answer");
        check(((Integer)policy.invoke(null,0,1,2,0,0L,0L,0L))==0,"native stale answer");
        check(((Integer)policy.invoke(null,1,4,2,2,100L,200L,100L))==0,"native expired ownership");
        check(((Integer)policy.invoke(null,1,4,2,2,100L,199L,100L))==1,"native acknowledged ownership");
        check(((Integer)policy.invoke(null,99,0,0,0,0L,0L,0L))==-1,"native invalid operation");
        Log.i("N2K02-NativeSmoke","Verified Rust call authority policy");
        String sample="fake\t123\nignored\tfoo\nfake\t\t7\n".repeat(1000);
        java.lang.reflect.Method m=bridge.getMethod("countContacts",String.class);
        check(((Integer)m.invoke(null,sample))==2000,"ASCII contact count");
        check(((Integer)m.invoke(null,"fake\t١"))==-1,"Unicode fallback");
        java.lang.reflect.Method rows=bridge.getMethod("contactRows",String.class);
        int[] offsets=(int[])rows.invoke(null,sample);
        check(offsets.length==6000 && java.util.Arrays.equals(java.util.Arrays.copyOfRange(offsets,0,3),new int[]{0,4,8}),"ASCII contact row offsets");
        check(rows.invoke(null,"fake\t١")==null,"Unicode framing fallback");
        check(rows.invoke(null,"\t1\n".repeat(100001))==null,"bounded native row count");
        java.lang.reflect.Method chunk=bridge.getMethod("chunkContacts",String.class,int[].class,char[].class,int[].class,int.class);
        char[] serialized=new char[7];int[] chunkEnds=new int[1];
        check(((Integer)chunk.invoke(null,"a|b 1",new int[]{3,5},serialized,chunkEnds,12))==1,"native outbound frame");
        check(new String(serialized,0,chunkEnds[0]).equals("a b\t1\n"),"native outbound exact serialization");
        check(((Integer)chunk.invoke(null,"aé 12",new int[]{3,5},serialized,chunkEnds,12))==-1,"native outbound Unicode fallback");
        Log.i("N2K02-NativeSmoke","Verified native outbound contact serialization");
        Log.i("N2K02-NativeSmoke","Verified native contact snapshot framing");
        java.lang.reflect.Method predict=bridge.getMethod("predictScores",double[].class,int[].class,int[].class,double[].class);
        double[] scores=new double[2];
        check(Boolean.TRUE.equals(predict.invoke(null,new double[]{0,0,1,0,1,0,0,1,2,0},new int[]{1,2},new int[]{0,1},scores)),"predict model native");
        check(Math.abs(scores[0]-.3)<1e-12&&Math.abs(scores[1]-5.2)<1e-12,"predict model scores");
    }
}
