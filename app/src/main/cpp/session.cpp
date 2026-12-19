#include <jni.h>
#include <pthread.h>
#include <signal.h>
#include <sys/un.h>
#include <cstring>
extern "C" {
#include "libdisplay_daemon/display_daemon.h"
}

// Calls are serialized by the service's single worker.
static daemon_ctx *session = nullptr;
static pthread_t worker;

static void *run(void *context) {
    pthread_setname_np(pthread_self(), "AnlandDaemon");
    daemon_run(static_cast<daemon_ctx *>(context));
    return nullptr;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_cutefish_android_SessionService_openDaemon(JNIEnv *env, jobject, jstring socket) {
    if (session) return JNI_TRUE;
    const char *path = env->GetStringUTFChars(socket, nullptr);
    if (!path) return JNI_FALSE;
    signal(SIGPIPE, SIG_IGN);
    bool ok = strlen(path) < sizeof(sockaddr_un::sun_path) && daemon_create(&session, path) == 0;
    env->ReleaseStringUTFChars(socket, path);
    if (!ok) return JNI_FALSE;
    if (pthread_create(&worker, nullptr, run, session) == 0) return JNI_TRUE;
    daemon_destroy(session);
    session = nullptr;
    return JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_cutefish_android_SessionService_closeDaemon(JNIEnv *, jobject) {
    if (!session) return;
    daemon_stop(session);
    pthread_join(worker, nullptr);
    daemon_destroy(session);
    session = nullptr;
}
