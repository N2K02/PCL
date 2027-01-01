#include <jni.h>
#include <stdint.h>
#include <stddef.h>

extern int32_t contact_count(const uint16_t*,size_t);
JNIEXPORT jint JNICALL Java_com_pcl_app_NativeApp_countContacts(JNIEnv *env,jclass cls,jstring value){
 (void)cls; if(!value)return -1; jsize n=(*env)->GetStringLength(env,value); if(n>8000000)return -1;
 const jchar *p=(*env)->GetStringChars(env,value,NULL); if(!p)return -1;
 jint result=contact_count(p,(size_t)n); (*env)->ReleaseStringChars(env,value,p);return result;
}

extern int32_t contact_row_offsets(const uint16_t*,size_t,int32_t*,size_t);
JNIEXPORT jintArray JNICALL Java_com_pcl_app_NativeApp_contactRows(JNIEnv *env,jclass cls,jstring value){
 (void)cls;
 if(!value)return NULL;
 jsize n=(*env)->GetStringLength(env,value);
 if(n>8000000)return NULL;
 const jchar *p=(*env)->GetStringChars(env,value,NULL);
 if(!p)return NULL;
 jint count=contact_count(p,(size_t)n);
 if(count<0||count>100000){(*env)->ReleaseStringChars(env,value,p);return NULL;}
 jintArray result=(*env)->NewIntArray(env,count*3);
 if(!result||count==0){(*env)->ReleaseStringChars(env,value,p);return result;}
 jint *out=(*env)->GetIntArrayElements(env,result,NULL);
 if(!out){(*env)->ReleaseStringChars(env,value,p);return NULL;}
 jint valid=contact_row_offsets(p,(size_t)n,out,(size_t)count*3);
 (*env)->ReleaseIntArrayElements(env,result,out,valid?0:JNI_ABORT);
 (*env)->ReleaseStringChars(env,value,p);
 return valid?result:NULL;
}

extern int32_t predict_scores(const double*,size_t,const int32_t*,const int32_t*,size_t,double*);
JNIEXPORT jboolean JNICALL Java_com_pcl_app_NativeApp_predictScores(JNIEnv *env,jclass cls,jdoubleArray features,jintArray ends,jintArray newest,jdoubleArray out){
 (void)cls; if(!features||!ends||!newest||!out)return JNI_FALSE;
 jsize n=(*env)->GetArrayLength(env,features),g=(*env)->GetArrayLength(env,ends);
 if(n<5||n>500||n%5||g<1||g>100||(*env)->GetArrayLength(env,newest)!=g||(*env)->GetArrayLength(env,out)!=g)return JNI_FALSE;
 jdouble f[500],scores[100];jint e[100],recent[100];
 (*env)->GetDoubleArrayRegion(env,features,0,n,f);(*env)->GetIntArrayRegion(env,ends,0,g,e);(*env)->GetIntArrayRegion(env,newest,0,g,recent);
 if((*env)->ExceptionCheck(env)||!predict_scores(f,(size_t)n,e,recent,(size_t)g,scores))return JNI_FALSE;
 (*env)->SetDoubleArrayRegion(env,out,0,g,scores);
 return (*env)->ExceptionCheck(env)?JNI_FALSE:JNI_TRUE;
}


extern int32_t dial_search(const uint16_t*,size_t,const int32_t*,size_t,const uint16_t*,size_t,int32_t*,size_t);
JNIEXPORT jint JNICALL Java_com_pcl_app_NativeApp_searchDial(JNIEnv *env,jclass cls,jobject text,jobject ends,jstring query,jint limit,jintArray out){
 (void)cls;
 if(!text||!ends||!query||!out||limit<1||limit>50)return -1;
 jlong bytes=(*env)->GetDirectBufferCapacity(env,text),offsetbytes=(*env)->GetDirectBufferCapacity(env,ends);
 jsize n=(*env)->GetStringLength(env,query);
 if(bytes<2||bytes>2000000||bytes%2||offsetbytes<8||offsetbytes>240000||offsetbytes%8||
    n<2||n>256||(*env)->GetArrayLength(env,out)!=limit)return -1;
 const uint16_t *data=(*env)->GetDirectBufferAddress(env,text);
 const int32_t *offsets=(*env)->GetDirectBufferAddress(env,ends);
 if(!data||!offsets||(*env)->ExceptionCheck(env))return -1;
 const jchar *q=(*env)->GetStringChars(env,query,NULL);if(!q)return -1;
 jint result[50];
 jint count=dial_search(data,(size_t)bytes/2,offsets,(size_t)offsetbytes/4,q,(size_t)n,result,(size_t)limit);
 (*env)->ReleaseStringChars(env,query,q);
 if(count<0||count>limit)return -1;
 if(count>0)(*env)->SetIntArrayRegion(env,out,0,count,result);
 return (*env)->ExceptionCheck(env)?-1:count;
}

extern int32_t chunk_contacts(const uint16_t*,size_t,const int32_t*,size_t,uint16_t*,size_t,int32_t*,size_t,size_t);
JNIEXPORT jint JNICALL Java_com_pcl_app_NativeApp_chunkContacts(JNIEnv *env,jclass cls,jstring raw,jintArray ends,jcharArray out,jintArray chunkends,jint maxchars){
 (void)cls;
 if(!raw||!ends||!out||!chunkends||maxchars<1||maxchars>12000||(*env)->IsSameObject(env,ends,chunkends))return -1;
 jsize n=(*env)->GetStringLength(env,raw),e=(*env)->GetArrayLength(env,ends);
 jsize o=(*env)->GetArrayLength(env,out),c=(*env)->GetArrayLength(env,chunkends);
 if(n<0||n>8000000||e<2||e>60000||e%2||o!=n+e||o>8000000||c!=e/2)return -1;
 const jchar *r=(*env)->GetStringChars(env,raw,NULL);if(!r)return -1;
 jint *ep=(*env)->GetIntArrayElements(env,ends,NULL);
 if(!ep){(*env)->ReleaseStringChars(env,raw,r);return -1;}
 jchar *op=(*env)->GetCharArrayElements(env,out,NULL);
 if(!op){(*env)->ReleaseIntArrayElements(env,ends,ep,JNI_ABORT);(*env)->ReleaseStringChars(env,raw,r);return -1;}
 jint *cp=(*env)->GetIntArrayElements(env,chunkends,NULL);
 jint result=-1;
 if(cp){result=chunk_contacts(r,(size_t)n,ep,(size_t)e,op,(size_t)o,cp,(size_t)c,(size_t)maxchars);
        (*env)->ReleaseIntArrayElements(env,chunkends,cp,result>=0?0:JNI_ABORT);}
 (*env)->ReleaseCharArrayElements(env,out,op,result>=0?0:JNI_ABORT);
 (*env)->ReleaseIntArrayElements(env,ends,ep,JNI_ABORT);
 (*env)->ReleaseStringChars(env,raw,r);
 return (*env)->ExceptionCheck(env)?-1:result;
}

extern int64_t receive_state(int64_t,int32_t,int64_t);
JNIEXPORT jlong JNICALL Java_com_pcl_app_NativeApp_receiveState(JNIEnv *env,jclass cls,jlong state,jint op,jlong arg){
 (void)env;(void)cls;return receive_state(state,op,arg);
}
extern int32_t contact_hash_format(const uint16_t*,size_t);
JNIEXPORT jint JNICALL Java_com_pcl_app_NativeApp_contactHashFormat(JNIEnv *env,jclass cls,jstring value){
 (void)cls;if(!value)return 0;
 jsize n=(*env)->GetStringLength(env,value);
 if(n!=64)return 0;
 jchar text[64];(*env)->GetStringRegion(env,value,0,n,text);
 if((*env)->ExceptionCheck(env))return -1;
 return contact_hash_format(text,(size_t)n);
}
extern int64_t ring_state(int32_t,int64_t,int64_t,int64_t,int32_t,int64_t,int64_t);
JNIEXPORT jlong JNICALL Java_com_pcl_app_NativeApp_ringState(JNIEnv *env,jclass cls,jint op,jlong confirmed,jlong max,jlong now,jint refresh,jlong response,jlong pending){
 (void)env;(void)cls;return ring_state(op,confirmed,max,now,refresh,response,pending);
}
extern int32_t recovery_state(int32_t,int32_t);
JNIEXPORT jint JNICALL Java_com_pcl_app_NativeApp_recoveryState(JNIEnv *env,jclass cls,jint awaiting,jint idle){
 (void)env;(void)cls;return recovery_state(awaiting,idle);
}

extern int32_t call_policy_decide(int32_t,int32_t,int32_t,int32_t,int64_t,int64_t,int64_t);
JNIEXPORT jint JNICALL Java_com_pcl_app_NativeApp_callPolicy(JNIEnv *env,jclass cls,jint op,jint a,jint b,jint flags,jlong start,jlong now,jlong window){
 (void)env;(void)cls;return call_policy_decide(op,a,b,flags,start,now,window);
}

extern int64_t link_policy(int32_t,int64_t,int64_t,int64_t,int64_t);
JNIEXPORT jlong JNICALL Java_com_pcl_app_NativeApp_linkPolicy(JNIEnv *env,jclass cls,jint op,jlong a,jlong b,jlong c,jlong d){
 (void)env;(void)cls;return link_policy(op,a,b,c,d);
}

extern void *secure_session_new(const uint8_t*,int32_t);
extern int32_t secure_session_step(void*,int32_t,const uint8_t*,size_t,uint8_t*,size_t);
extern void secure_session_free(void*);
JNIEXPORT jlong JNICALL Java_com_pcl_app_NativeApp_newSecureSession(JNIEnv *env,jclass cls,jbyteArray key,jboolean initiator){
 (void)cls;if(!key||(*env)->GetArrayLength(env,key)!=32)return 0;
 jbyte secret[32];
 (*env)->GetByteArrayRegion(env,key,0,32,secret);
 if((*env)->ExceptionCheck(env)){for(volatile jbyte *p=secret;p<secret+32;p++)*p=0;return 0;}
 void *h=secure_session_new((const uint8_t*)secret,initiator?1:0);
 for(volatile jbyte *p=secret;p<secret+32;p++)*p=0;
 return (jlong)(uintptr_t)h;
}
JNIEXPORT jint JNICALL Java_com_pcl_app_NativeApp_secureStep(JNIEnv *env,jclass cls,jlong h,jint op,jbyteArray input,jbyteArray output){
 (void)cls;
 if(!h||!input||!output||(*env)->IsSameObject(env,input,output))return -1;
 jsize n=(*env)->GetArrayLength(env,input),m=(*env)->GetArrayLength(env,output);
 if(n<0||m<0||n>65535||m>65535)return -1;
 if(!((op==0&&n==0&&m==48)||(op==1&&n==48&&m==0)||(op==2&&n>=1&&n<=65519&&m==n+16)||(op==3&&n>=17&&m==n-16)))return -1;
 jbyte *in=n?(*env)->GetByteArrayElements(env,input,NULL):NULL;
 if(n&&!in)return -1;
 jbyte *out=m?(*env)->GetByteArrayElements(env,output,NULL):NULL;
 jint result=-1;
 if(!m||out)result=secure_session_step((void*)(uintptr_t)h,op,(const uint8_t*)in,(size_t)n,(uint8_t*)out,(size_t)m);
 if(out)(*env)->ReleaseByteArrayElements(env,output,out,result>=0?0:JNI_ABORT);
 if(in)(*env)->ReleaseByteArrayElements(env,input,in,JNI_ABORT);
 return (*env)->ExceptionCheck(env)?-1:result;
}
JNIEXPORT void JNICALL Java_com_pcl_app_NativeApp_closeSecureSession(JNIEnv *env,jclass cls,jlong h){
 (void)env;(void)cls;secure_session_free((void*)(uintptr_t)h);
}

extern int32_t voice_loopback(const int16_t*,size_t,int16_t*,float*);
extern int32_t voice_tone(int16_t*,size_t);
JNIEXPORT jboolean JNICALL Java_com_pcl_app_NativeApp_voiceLoopback(JNIEnv *env,jclass cls,jshortArray input,jshortArray output,jfloatArray metrics){
 (void)cls;if(!input||!output||!metrics||(*env)->IsSameObject(env,input,output))return JNI_FALSE;
 jsize n=(*env)->GetArrayLength(env,input);
 if(n<320||n>32000||n%320||(*env)->GetArrayLength(env,output)!=n||(*env)->GetArrayLength(env,metrics)!=7)return JNI_FALSE;
 jshort *src=(*env)->GetShortArrayElements(env,input,NULL);if(!src)return JNI_FALSE;
 jshort *dst=(*env)->GetShortArrayElements(env,output,NULL);
 jfloat results[7];jint ok=dst?voice_loopback(src,(size_t)n,dst,results):0;
 if(dst)(*env)->ReleaseShortArrayElements(env,output,dst,ok?0:JNI_ABORT);
 (*env)->ReleaseShortArrayElements(env,input,src,JNI_ABORT);
 if(ok)(*env)->SetFloatArrayRegion(env,metrics,0,7,results);
 return ok&&!(*env)->ExceptionCheck(env)?JNI_TRUE:JNI_FALSE;
}
JNIEXPORT jboolean JNICALL Java_com_pcl_app_NativeApp_voiceTone(JNIEnv *env,jclass cls,jshortArray output){
 (void)cls;if(!output)return JNI_FALSE;
 jsize n=(*env)->GetArrayLength(env,output);
 if(n<320||n>32000||n%320)return JNI_FALSE;
 jshort *dst=(*env)->GetShortArrayElements(env,output,NULL);if(!dst)return JNI_FALSE;
 jint ok=voice_tone(dst,(size_t)n);
 (*env)->ReleaseShortArrayElements(env,output,dst,ok?0:JNI_ABORT);
 return ok&&!(*env)->ExceptionCheck(env)?JNI_TRUE:JNI_FALSE;
}

extern int32_t advanced_policy(int32_t,int32_t,int32_t,int32_t,int32_t);
JNIEXPORT jint JNICALL Java_com_pcl_app_NativeApp_advancedPolicy(JNIEnv *env,jclass cls,jint op,jint state,jint caps,jint eligible,jint argument){
 (void)env;(void)cls;return advanced_policy(op,state,caps,eligible,argument);
}

extern void *voice_stream_new(int64_t);
extern void voice_stream_close(void*);
extern int32_t voice_stream_encode(void*,const int16_t*,uint8_t*);
extern int32_t voice_stream_push(void*,const uint8_t*,size_t);
extern int32_t voice_stream_render(void*,int16_t*);
JNIEXPORT jlong JNICALL Java_com_pcl_app_NativeApp_voiceStreamNew(JNIEnv *env,jclass cls,jlong lease){
 (void)env;(void)cls;return (jlong)(uintptr_t)voice_stream_new(lease);
}
JNIEXPORT void JNICALL Java_com_pcl_app_NativeApp_voiceStreamClose(JNIEnv *env,jclass cls,jlong h){
 (void)env;(void)cls;voice_stream_close((void*)(uintptr_t)h);
}
JNIEXPORT jint JNICALL Java_com_pcl_app_NativeApp_voiceStreamEncode(JNIEnv *env,jclass cls,jlong h,jshortArray pcm,jbyteArray output){
 (void)cls;if(!h||!pcm||!output||(*env)->GetArrayLength(env,pcm)!=320||(*env)->GetArrayLength(env,output)!=1288)return -1;
 jshort samples[320];uint8_t data[1288];(*env)->GetShortArrayRegion(env,pcm,0,320,samples);
 if((*env)->ExceptionCheck(env))return -1;
 jint n=voice_stream_encode((void*)(uintptr_t)h,samples,data);
 if(n>0&&n<=1288)(*env)->SetByteArrayRegion(env,output,0,n,(jbyte*)data);
 return (*env)->ExceptionCheck(env)?-1:n;
}
JNIEXPORT jboolean JNICALL Java_com_pcl_app_NativeApp_voiceStreamPush(JNIEnv *env,jclass cls,jlong h,jbyteArray packet){
 (void)cls;if(!h||!packet)return JNI_FALSE;
 jsize n=(*env)->GetArrayLength(env,packet);if(n<13||n>1288)return JNI_FALSE;
 jbyte data[1288];(*env)->GetByteArrayRegion(env,packet,0,n,data);
 if((*env)->ExceptionCheck(env))return JNI_FALSE;
 return voice_stream_push((void*)(uintptr_t)h,(uint8_t*)data,(size_t)n)?JNI_TRUE:JNI_FALSE;
}
JNIEXPORT jint JNICALL Java_com_pcl_app_NativeApp_voiceStreamRender(JNIEnv *env,jclass cls,jlong h,jshortArray output){
 (void)cls;if(!h||!output||(*env)->GetArrayLength(env,output)!=320)return -1;
 jshort data[320];jint n=voice_stream_render((void*)(uintptr_t)h,data);
 if(n>=0)(*env)->SetShortArrayRegion(env,output,0,320,data);
 return (*env)->ExceptionCheck(env)?-1:n;
}

extern int32_t advanced_snapshot(const uint16_t*,size_t,const uint16_t*,size_t,int64_t*);
JNIEXPORT jlongArray JNICALL Java_com_pcl_app_NativeApp_advancedSnapshot(JNIEnv* env,jclass cls,jstring revision,jstring body){
 (void)cls;
 if(!revision||!body)return NULL;
 jsize rn=(*env)->GetStringLength(env,revision),bn=(*env)->GetStringLength(env,body);
 if(rn<1||rn>19||bn<0||bn>512)return NULL;
 jchar rev[19],text[512];
 (*env)->GetStringRegion(env,revision,0,rn,rev);
 if((*env)->ExceptionCheck(env))return NULL;
 if(bn>0)(*env)->GetStringRegion(env,body,0,bn,text);
 if((*env)->ExceptionCheck(env))return NULL;
 int64_t decoded[25];
 int32_t n=advanced_snapshot((const uint16_t*)rev,(size_t)rn,(const uint16_t*)text,(size_t)bn,decoded);
 if(n<1||n>25||(n-1)%3!=0)return NULL;
 jlong values[25];for(int32_t i=0;i<n;i++)values[i]=(jlong)decoded[i];
 jlongArray result=(*env)->NewLongArray(env,n);
 if(result)(*env)->SetLongArrayRegion(env,result,0,n,values);
 return result;
}
