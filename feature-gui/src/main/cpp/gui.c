// The GUI renderer's native half: zstd unpacking and copying pixels into
// AHardwareBuffers, which Java can't lock. Kotlin does everything else.
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
#include <jni.h>
#include <limits.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

// From the vendored zstddeclib.c, which has no separate header.
typedef struct ZSTD_DCtx_s ZSTD_DCtx;
ZSTD_DCtx *ZSTD_createDCtx(void);
size_t ZSTD_freeDCtx(ZSTD_DCtx *dctx);
size_t ZSTD_decompressDCtx(ZSTD_DCtx *dctx, void *dst, size_t dstCapacity, const void *src, size_t srcSize);
unsigned ZSTD_isError(size_t code);
unsigned long long ZSTD_getFrameContentSize(const void *src, size_t srcSize);
size_t ZSTD_findFrameCompressedSize(const void *src, size_t srcSize);
// ZSTD_CONTENTSIZE_ERROR; ZSTD_CONTENTSIZE_UNKNOWN is the one above it.
#define CONTENTSIZE_ERROR (0ULL - 2)

// The most frames zstdFrames lists.
#define MAX_FRAMES 64

static pthread_key_t dctx_key;
static pthread_once_t dctx_once = PTHREAD_ONCE_INIT;

static void free_dctx(void *d) { ZSTD_freeDCtx(d); }
static void make_key(void) { pthread_key_create(&dctx_key, free_dctx); }

// One decompression context per thread, kept for its lifetime.
static ZSTD_DCtx *thread_dctx(void) {
	pthread_once(&dctx_once, make_key);
	ZSTD_DCtx *d = pthread_getspecific(dctx_key);
	if (!d) {
		d = ZSTD_createDCtx();
		pthread_setspecific(dctx_key, d);
	}
	return d;
}

// Decompresses src[src_off, src_off+src_len) (concatenated zstd frames) into
// dst[off, off+len). Returns the decompressed length, or -1 when the data is
// corrupt or not exactly len.
JNIEXPORT jint JNICALL Java_dev_nickolaj_pocketnix_gui_GuiNative_zstdDecompress(
	JNIEnv *env, jclass cls, jbyteArray src, jint src_off, jint src_len, jbyteArray dst, jint off, jint len) {
	if (src_off < 0 || src_len < 0 || (*env)->GetArrayLength(env, src) - src_off < src_len) return -1;
	if (off < 0 || len < 0 || (*env)->GetArrayLength(env, dst) - off < len) return -1;
	ZSTD_DCtx *dctx = thread_dctx();
	if (!dctx) return -1;
	jbyte *s = (*env)->GetPrimitiveArrayCritical(env, src, NULL);
	jbyte *d = (*env)->GetPrimitiveArrayCritical(env, dst, NULL);
	size_t n = (s && d) ? ZSTD_decompressDCtx(dctx, d + off, (size_t)len, s + src_off, (size_t)src_len) : (size_t)-1;
	if (d) (*env)->ReleasePrimitiveArrayCritical(env, dst, d, 0);
	if (s) (*env)->ReleasePrimitiveArrayCritical(env, src, s, JNI_ABORT);
	if (ZSTD_isError(n) || n != (size_t)len) return -1;
	return (jint)n;
}

// Lists src's zstd frames: for each, the offset it ends at and its
// decompressed size, interleaved. NULL when src isn't whole frames that each
// state their size, or has more than MAX_FRAMES.
JNIEXPORT jlongArray JNICALL Java_dev_nickolaj_pocketnix_gui_GuiNative_zstdFrames(JNIEnv *env, jclass cls, jbyteArray src) {
	jlong frames[2 * MAX_FRAMES];
	int n = 0, ok = 1;
	size_t len = (size_t)(*env)->GetArrayLength(env, src);
	jbyte *s = (*env)->GetPrimitiveArrayCritical(env, src, NULL);
	if (!s) return NULL;
	for (size_t pos = 0; pos < len; n++) {
		if (n == MAX_FRAMES) {
			ok = 0;
			break;
		}
		unsigned long long size = ZSTD_getFrameContentSize(s + pos, len - pos);
		size_t c = ZSTD_findFrameCompressedSize(s + pos, len - pos);
		if (size >= CONTENTSIZE_ERROR || ZSTD_isError(c)) {
			ok = 0;
			break;
		}
		pos += c;
		frames[2 * n] = (jlong)pos;
		frames[2 * n + 1] = (jlong)size;
	}
	(*env)->ReleasePrimitiveArrayCritical(env, src, s, JNI_ABORT);
	if (!ok) return NULL;
	jlongArray out = (*env)->NewLongArray(env, 2 * n);
	if (out) (*env)->SetLongArrayRegion(env, out, 0, 2 * n, frames);
	return out;
}

// Copies rects (x, y, w, h each; NULL for the whole buffer) of src, packed
// rows src_width * 4 bytes wide, into the locked buffer. Returns 0, or a
// negative errno-style code from the lock.
JNIEXPORT jint JNICALL Java_dev_nickolaj_pocketnix_gui_GuiNative_copyRects(
	JNIEnv *env, jclass cls, jobject buffer, jbyteArray src, jint src_width, jintArray rects, jint count) {
	AHardwareBuffer *ahb = AHardwareBuffer_fromHardwareBuffer(env, buffer);
	if (!ahb || src_width <= 0 || src_width > INT32_MAX / 4) return -22;
	AHardwareBuffer_Desc desc;
	AHardwareBuffer_describe(ahb, &desc);
	jsize src_size = (*env)->GetArrayLength(env, src);
	int src_height = src_size / (src_width * 4);
	int w = (int)desc.width < src_width ? (int)desc.width : src_width;
	int h = (int)desc.height < src_height ? (int)desc.height : src_height;

	jint stack_rects[64 * 4];
	jint *heap_rects = NULL;
	jint *r = stack_rects;
	int n = 1;
	if (rects) {
		if (count < 0 || count > INT32_MAX / 4 || (*env)->GetArrayLength(env, rects) < count * 4) return -22;
		if (count == 0) return 0;
		n = count;
		if (n > 64) {
			heap_rects = malloc((size_t)n * 4 * sizeof(jint));
			if (!heap_rects) return -12;
			r = heap_rects;
		}
		(*env)->GetIntArrayRegion(env, rects, 0, n * 4, r);
		if ((*env)->ExceptionCheck(env)) {
			free(heap_rects);
			return -22;
		}
	} else {
		stack_rects[0] = 0;
		stack_rects[1] = 0;
		stack_rects[2] = w;
		stack_rects[3] = h;
	}

	// The lock's bounds are a hint to gralloc: the union of the rects.
	ARect bounds = {w, h, 0, 0};
	for (int i = 0; i < n; i++) {
		int64_t x0 = r[i * 4];
		int64_t y0 = r[i * 4 + 1];
		int64_t rw = r[i * 4 + 2];
		int64_t rh = r[i * 4 + 3];
		if (rw <= 0 || rh <= 0) continue;
		int64_t x1 = x0 + rw;
		int64_t y1 = y0 + rh;
		if (x0 < 0) x0 = 0;
		if (y0 < 0) y0 = 0;
		if (x1 > w) x1 = w;
		if (y1 > h) y1 = h;
		if (x1 <= x0 || y1 <= y0) continue;
		if ((int)x0 < bounds.left) bounds.left = (int)x0;
		if ((int)y0 < bounds.top) bounds.top = (int)y0;
		if ((int)x1 > bounds.right) bounds.right = (int)x1;
		if ((int)y1 > bounds.bottom) bounds.bottom = (int)y1;
	}
	if (bounds.right <= bounds.left || bounds.bottom <= bounds.top) {
		free(heap_rects);
		return 0;
	}

	void *mapped = NULL;
	int err = AHardwareBuffer_lock(ahb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, &bounds, &mapped);
	if (err != 0) {
		free(heap_rects);
		return err < 0 ? err : -err;
	}
	jbyte *s = (*env)->GetPrimitiveArrayCritical(env, src, NULL);
	if (s) {
		size_t dst_stride = (size_t)desc.stride * 4, src_stride = (size_t)src_width * 4;
		for (int i = 0; i < n; i++) {
			int64_t x0 = r[i * 4];
			int64_t y0 = r[i * 4 + 1];
			int64_t rw = r[i * 4 + 2];
			int64_t rh = r[i * 4 + 3];
			if (rw <= 0 || rh <= 0) continue;
			int64_t x1 = x0 + rw;
			int64_t y1 = y0 + rh;
			if (x0 < 0) x0 = 0;
			if (y0 < 0) y0 = 0;
			if (x1 > w) x1 = w;
			if (y1 > h) y1 = h;
			if (x1 <= x0 || y1 <= y0) continue;
			size_t row = (size_t)(x1 - x0) * 4;
			for (int64_t y = y0; y < y1; y++)
				memcpy((char *)mapped + (size_t)y * dst_stride + (size_t)x0 * 4, s + (size_t)y * src_stride + (size_t)x0 * 4, row);
		}
		(*env)->ReleasePrimitiveArrayCritical(env, src, s, JNI_ABORT);
	}
	// A NULL fence: the unlock waits until the writes are visible to the GPU and composer.
	AHardwareBuffer_unlock(ahb, NULL);
	free(heap_rects);
	return s ? 0 : -12;
}
