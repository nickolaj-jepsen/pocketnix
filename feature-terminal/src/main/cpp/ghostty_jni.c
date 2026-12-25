// GhosttyNative's native half: only hands bytes across, all of it over a live handle. Bounds are GhosttyNative's.
#include <jni.h>
#include <stdlib.h>

#include "ghostty_shim.h"

#define FN(name) JNIEXPORT JNICALL Java_dev_nickolaj_pocketnix_terminal_ghostty_GhosttyNative_##name

static pn_term *term(jlong handle) {
  return (pn_term *)(intptr_t)handle;
}

// A new array of [b]; null when empty, or when the VM is out of memory, whose error then stands.
static jbyteArray array(JNIEnv *env, pn_bytes b) {
  if (b.len == 0 || b.len > INT32_MAX) return NULL;
  jbyteArray out = (*env)->NewByteArray(env, (jsize)b.len);
  if (out) (*env)->SetByteArrayRegion(env, out, 0, (jsize)b.len, (const jbyte *)b.data);
  return out;
}

jlong FN(create)(JNIEnv *env, jobject self, jint columns, jint rows, jint cellWidth, jint cellHeight, jint scrollback, jbyteArray version) {
  (void)self;
  jsize len = (*env)->GetArrayLength(env, version);
  jbyte *bytes = (*env)->GetByteArrayElements(env, version, NULL);
  if (!bytes) return 0;
  pn_term *t = pn_new((uint16_t)columns, (uint16_t)rows, (uint32_t)cellWidth, (uint32_t)cellHeight, (size_t)scrollback, (const uint8_t *)bytes, (size_t)len);
  (*env)->ReleaseByteArrayElements(env, version, bytes, JNI_ABORT);
  return (jlong)(intptr_t)t;
}

void FN(free)(JNIEnv *env, jobject self, jlong handle) {
  (void)env;
  (void)self;
  pn_free(term(handle));
}

jintArray FN(defaultPalette)(JNIEnv *env, jobject self) {
  (void)self;
  uint32_t palette[PN_PALETTE_SIZE];
  if (!pn_default_palette(palette)) return NULL;
  jintArray out = (*env)->NewIntArray(env, PN_PALETTE_SIZE);
  if (out) (*env)->SetIntArrayRegion(env, out, 0, PN_PALETTE_SIZE, (const jint *)palette);
  return out;
}

void FN(write)(JNIEnv *env, jobject self, jlong handle, jbyteArray data, jint offset, jint count) {
  (void)self;
  jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
  if (!bytes) return;
  pn_write(term(handle), (const uint8_t *)bytes + offset, (size_t)count);
  (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
}

void FN(resize)(JNIEnv *env, jobject self, jlong handle, jint columns, jint rows, jint cellWidth, jint cellHeight) {
  (void)env;
  (void)self;
  pn_resize(term(handle), (uint16_t)columns, (uint16_t)rows, (uint32_t)cellWidth, (uint32_t)cellHeight);
}

void FN(reset)(JNIEnv *env, jobject self, jlong handle) {
  (void)env;
  (void)self;
  pn_reset(term(handle));
}

void FN(setTheme)(JNIEnv *env, jobject self, jlong handle, jintArray palette) {
  (void)self;
  jint colors[PN_PALETTE_SIZE];
  (*env)->GetIntArrayRegion(env, palette, 0, PN_PALETTE_SIZE, colors);
  if ((*env)->ExceptionCheck(env)) return;
  pn_set_theme(term(handle), (const uint32_t *)colors);
}

jbyteArray FN(takeEvents)(JNIEnv *env, jobject self, jlong handle) {
  (void)self;
  return array(env, pn_take_events(term(handle)));
}

jboolean FN(alternateScreen)(JNIEnv *env, jobject self, jlong handle) {
  (void)env;
  (void)self;
  return pn_alternate_screen(term(handle));
}

jboolean FN(mouseTracking)(JNIEnv *env, jobject self, jlong handle) {
  (void)env;
  (void)self;
  return pn_mouse_tracking(term(handle));
}

jboolean FN(bracketedPaste)(JNIEnv *env, jobject self, jlong handle) {
  (void)env;
  (void)self;
  return pn_bracketed_paste(term(handle));
}

jboolean FN(synchronizedOutput)(JNIEnv *env, jobject self, jlong handle) {
  (void)env;
  (void)self;
  return pn_synchronized_output(term(handle));
}

jbyteArray FN(title)(JNIEnv *env, jobject self, jlong handle) {
  (void)self;
  return array(env, pn_title(term(handle)));
}

jbyteArray FN(key)(JNIEnv *env, jobject self, jlong handle, jint keyCode, jint metaState) {
  (void)self;
  return array(env, pn_key(term(handle), keyCode, metaState));
}

jbyteArray FN(transcript)(JNIEnv *env, jobject self, jlong handle, jboolean main) {
  (void)self;
  return array(env, pn_transcript(term(handle), main));
}

jint FN(scrollbackRows)(JNIEnv *env, jobject self, jlong handle, jboolean main) {
  (void)env;
  (void)self;
  return pn_scrollback_rows(term(handle), main);
}

jbyteArray FN(rows)(JNIEnv *env, jobject self, jlong handle, jboolean main) {
  (void)self;
  return array(env, pn_rows(term(handle), main));
}

jbyteArray FN(links)(JNIEnv *env, jobject self, jlong handle, jboolean main) {
  (void)self;
  return array(env, pn_links(term(handle), main));
}

void FN(dropCopy)(JNIEnv *env, jobject self, jlong handle) {
  (void)env;
  (void)self;
  pn_drop_copy(term(handle));
}

jint FN(render)(JNIEnv *env, jobject self, jlong handle, jobject buffer, jboolean full) {
  (void)self;
  uint8_t *dst = (*env)->GetDirectBufferAddress(env, buffer);
  jlong cap = (*env)->GetDirectBufferCapacity(env, buffer);
  if (!dst || cap <= 0) return 0;
  return (jint)pn_render(term(handle), dst, (size_t)(cap > INT32_MAX ? INT32_MAX : cap), full);
}

void FN(endHold)(JNIEnv *env, jobject self, jlong handle) {
  (void)env;
  (void)self;
  pn_end_hold(term(handle));
}

void FN(scroll)(JNIEnv *env, jobject self, jlong handle, jint rows) {
  (void)env;
  (void)self;
  pn_scroll(term(handle), rows);
}

jboolean FN(scrollToBottom)(JNIEnv *env, jobject self, jlong handle) {
  (void)env;
  (void)self;
  return pn_scroll_to_bottom(term(handle));
}

void FN(scrollToPrompt)(JNIEnv *env, jobject self, jlong handle, jint delta) {
  (void)env;
  (void)self;
  pn_scroll_to_prompt(term(handle), delta);
}

jboolean FN(select)(JNIEnv *env, jobject self, jlong handle, jint startRow, jint startColumn, jint endRow, jint endColumn) {
  (void)env;
  (void)self;
  return pn_select(term(handle), startRow, startColumn, endRow, endColumn);
}

jboolean FN(selectWord)(JNIEnv *env, jobject self, jlong handle, jint row, jint column) {
  (void)env;
  (void)self;
  return pn_select_word(term(handle), row, column);
}

void FN(clearSelection)(JNIEnv *env, jobject self, jlong handle) {
  (void)env;
  (void)self;
  pn_clear_selection(term(handle));
}

jbyteArray FN(selectionText)(JNIEnv *env, jobject self, jlong handle) {
  (void)self;
  return array(env, pn_selection_text(term(handle)));
}

jbyteArray FN(hyperlinkAt)(JNIEnv *env, jobject self, jlong handle, jint row, jint column) {
  (void)self;
  return array(env, pn_hyperlink_at(term(handle), row, column));
}

jbyteArray FN(mouse)(JNIEnv *env, jobject self, jlong handle, jint action, jint button, jfloat x, jfloat y, jint metaState) {
  (void)self;
  return array(env, pn_mouse(term(handle), action, button, x, y, metaState));
}
