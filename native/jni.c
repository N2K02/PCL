#include <jni.h>
#include <stdint.h>
#include <stddef.h>

extern int32_t contact_count(const uint16_t*,size_t);
JNIEXPORT jint JNICALL Java_com_pcl_app_NativeApp_countContacts(JNIEnv *env,jclass cls,jstring value){
 (void)cls; if(!value)return -1; jsize n=(*env)->GetStringLength(env,value); if(n>8000000)return -1;
 const jchar *p=(*env)->GetStringChars(env,value,NULL); if(!p)return -1;
 jint result=contact_count(p,(size_t)n); (*env)->ReleaseStringChars(env,value,p);return result;
}
