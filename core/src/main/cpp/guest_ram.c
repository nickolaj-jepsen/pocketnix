// GuestRam's native half: guest RAM, mapped read-only from the shared memory that
// backs it, made here or by another process. The lock keeps it mapped while a copy reads from it.
#define _GNU_SOURCE
#include <android/sharedmem.h>
#include <errno.h>
#include <jni.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#define GUEST_PAGE 4096
static pthread_rwlock_t guest_ram_lock = PTHREAD_RWLOCK_INITIALIZER;
static const uint8_t *guest_ram;
static size_t guest_ram_len;
static uint64_t guest_ram_base;

// Maps fd's first `size` bytes, read-only, as guest-physical [base, base + size),
// replacing any mapped before. Returns 0, or -errno with the last still mapped.
static int map_ram(int fd, uint64_t base, size_t size) {
	// A read past a short file's end is a SIGBUS. Ashmem, a device, refuses such a mapping itself.
	struct stat st;
	if (fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && (uint64_t)st.st_size < size) return -EINVAL;
	void *m = mmap(NULL, size, PROT_READ, MAP_SHARED, fd, 0);
	if (m == MAP_FAILED) return -errno;
	pthread_rwlock_wrlock(&guest_ram_lock);
	if (guest_ram) munmap((void *)guest_ram, guest_ram_len);
	guest_ram = m;
	guest_ram_len = size;
	guest_ram_base = base;
	pthread_rwlock_unlock(&guest_ram_lock);
	return 0;
}

// Makes and maps shared memory of `size` bytes standing for guest-physical
// [base, base + size), replacing any mapped before; base is the engine's
// (EngineCapabilities.guestRam). A memfd where asked, else what ASharedMemory
// makes (ashmem, unless sys.use_memfd). Returns its fd, or -errno.
JNIEXPORT jint JNICALL Java_dev_nickolaj_pocketnix_core_GuestRamNative_create(JNIEnv *env, jclass cls, jlong base, jlong size, jboolean memfd) {
	int fd = memfd ? memfd_create("pocketnix-guest-ram", MFD_CLOEXEC) : ASharedMemory_create("pocketnix-guest-ram", (size_t)size);
	if (fd < 0) return -errno;
	if (memfd && ftruncate(fd, (off_t)size) < 0) {
		int e = errno;
		close(fd);
		return -e;
	}
	int err = map_ram(fd, (uint64_t)base, (size_t)size);
	if (err) {
		close(fd);
		return err;
	}
	return fd;
}

// map_ram for the RAM another process made. fd stays the caller's.
JNIEXPORT jint JNICALL Java_dev_nickolaj_pocketnix_core_GuestRamNative_adopt(JNIEnv *env, jclass cls, jint fd, jlong base, jlong size) {
	return size > 0 ? map_ram(fd, (uint64_t)base, (size_t)size) : -EINVAL;
}

JNIEXPORT void JNICALL Java_dev_nickolaj_pocketnix_core_GuestRamNative_release(JNIEnv *env, jclass cls) {
	pthread_rwlock_wrlock(&guest_ram_lock);
	if (guest_ram) munmap((void *)guest_ram, guest_ram_len);
	guest_ram = NULL;
	guest_ram_len = 0;
	pthread_rwlock_unlock(&guest_ram_lock);
}

static uint64_t be64(const uint8_t *p) {
	uint64_t v = 0;
	for (int i = 0; i < 8; i++) v = v << 8 | p[i];
	return v;
}

// Copies the first len bytes of the guest pages that src lists (gui-protocol.md's
// PAGES) into dst. Returns 0; -22 for a list that doesn't cover exactly len
// bytes inside guest RAM, -19 with no guest RAM mapped.
JNIEXPORT jint JNICALL Java_dev_nickolaj_pocketnix_core_GuestRamNative_gather(JNIEnv *env, jclass cls, jbyteArray src, jbyteArray dst, jint len) {
	size_t n = (size_t)(*env)->GetArrayLength(env, src), pages = ((size_t)len + GUEST_PAGE - 1) / GUEST_PAGE;
	if (len < 0 || n != 4 + 8 * pages || (size_t)(*env)->GetArrayLength(env, dst) < (size_t)len) return -22;
	pthread_rwlock_rdlock(&guest_ram_lock);
	int err = guest_ram ? 0 : -19;
	uint8_t *s = err ? NULL : (*env)->GetPrimitiveArrayCritical(env, src, NULL);
	uint8_t *d = err ? NULL : (*env)->GetPrimitiveArrayCritical(env, dst, NULL);
	if (!err && (!s || !d)) err = -12;
	if (!err && ((uint32_t)s[0] << 24 | (uint32_t)s[1] << 16 | (uint32_t)s[2] << 8 | s[3]) != pages) err = -22;
	for (size_t i = 0; !err && i < pages; i++) {
		// Unsigned: an address below the base wraps past the end.
		uint64_t at = be64(s + 4 + 8 * i) - guest_ram_base;
		size_t chunk = (size_t)len - i * GUEST_PAGE < GUEST_PAGE ? (size_t)len - i * GUEST_PAGE : GUEST_PAGE;
		if (at > guest_ram_len || guest_ram_len - at < chunk) {
			err = -22;
			break;
		}
		memcpy(d + i * GUEST_PAGE, guest_ram + at, chunk);
	}
	if (d) (*env)->ReleasePrimitiveArrayCritical(env, dst, d, 0);
	if (s) (*env)->ReleasePrimitiveArrayCritical(env, src, s, JNI_ABORT);
	pthread_rwlock_unlock(&guest_ram_lock);
	return err;
}
