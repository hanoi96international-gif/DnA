/*
 * JNI für de.ayutv.player.dna.engine.PaintSize: wie groß die Bilder auf einer Bildfläche sind. Android bietet das in Java nur für die ganze Ansicht
 * an (SurfaceHolder.setFixedSize), und die richtet sich dann im Hauptthread neu aus.
 */
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <jni.h>

#define FN(name) Java_de_ayutv_player_dna_engine_PaintSize_##name

/* Breite << 32 | Höhe, wie die Ansicht sie vorgibt; 0 = nicht bekannt. */
JNIEXPORT jlong JNICALL FN(nativeWindow)(JNIEnv *env, jclass cls, jobject surface) {
    (void)cls;
    ANativeWindow *window = surface ? ANativeWindow_fromSurface(env, surface) : NULL;
    if (!window) return 0;
    int32_t width = ANativeWindow_getWidth(window);
    int32_t height = ANativeWindow_getHeight(window);
    ANativeWindow_release(window);
    return width > 0 && height > 0 ? ((jlong)width << 32) | (jlong)height : 0;
}

/* Die nächsten Bilder sind so groß, die Anzeige vergrößert sie auf die ganze Fläche; 0 × 0 = so groß wie die Ansicht. Das Farbformat bleibt. */
JNIEXPORT jboolean JNICALL FN(nativeSet)(JNIEnv *env, jclass cls, jobject surface, jint width, jint height) {
    (void)cls;
    ANativeWindow *window = surface ? ANativeWindow_fromSurface(env, surface) : NULL;
    if (!window) return JNI_FALSE;
    int32_t failed = ANativeWindow_setBuffersGeometry(window, width, height, ANativeWindow_getFormat(window));
    ANativeWindow_release(window);
    return failed ? JNI_FALSE : JNI_TRUE;
}
