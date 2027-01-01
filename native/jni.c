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
