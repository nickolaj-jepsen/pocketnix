// QemuNative: starting the engine's children, which java.lang.Process can't: it closes every
// inherited descriptor and has no PR_SET_PDEATHSIG. Between fork and exec this runs in a copy of
// a multi-threaded process, so only async-signal-safe calls.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <signal.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

#define CLOSE_RANGE_CLOEXEC_FLAG 4

static char **strings(JNIEnv *env, jobjectArray array) {
	jsize n = (*env)->GetArrayLength(env, array);
	char **out = calloc((size_t)n + 1, sizeof(char *));
	for (jsize i = 0; out && i < n; i++) {
		jstring s = (*env)->GetObjectArrayElement(env, array, i);
		const char *utf = (*env)->GetStringUTFChars(env, s, NULL);
		out[i] = utf ? strdup(utf) : NULL;
		if (utf) (*env)->ReleaseStringUTFChars(env, s, utf);
		(*env)->DeleteLocalRef(env, s);
	}
	return out;
}

static void free_strings(char **s) {
	for (char **p = s; p && *p; p++) free(*p);
	free(s);
}

// Everything from 3 up closes on exec. A kernel before 5.9 has no close_range.
static void cloexec_all(void) {
	if (syscall(__NR_close_range, 3, ~0U, CLOSE_RANGE_CLOEXEC_FLAG) == 0) return;
	struct rlimit limit;
	int max = getrlimit(RLIMIT_NOFILE, &limit) == 0 ? (int)limit.rlim_cur : 4096;
	for (int fd = 3; fd < max; fd++) fcntl(fd, F_SETFD, FD_CLOEXEC);
}

// Never returns; the parent reads errno from report.
static void child(pid_t parent, const char *path, char **argv, char **envp, const int *keep, jsize nkeep, const char *log, int report) {
	int err = 0;
	if (prctl(PR_SET_PDEATHSIG, SIGKILL) < 0) err = errno;
	// The forking thread may have gone before the prctl.
	if (!err && getppid() != parent) _exit(127);
	sigset_t none;
	sigemptyset(&none);
	sigprocmask(SIG_SETMASK, &none, NULL);
	// The runtime ignores it, and an ignored signal stays ignored across exec.
	signal(SIGPIPE, SIG_DFL);
	int in = open("/dev/null", O_RDONLY);
	int out = open(log, O_WRONLY | O_CREAT | O_TRUNC, 0600);
	if (!err && (in < 0 || out < 0)) err = errno;
	if (!err && (dup2(in, 0) < 0 || dup2(out, 1) < 0 || dup2(out, 2) < 0)) err = errno;
	cloexec_all();
	for (jsize i = 0; !err && i < nkeep; i++) {
		if (fcntl(keep[i], F_SETFD, 0) < 0) err = errno;
	}
	if (!err) {
		execve(path, argv, envp);
		err = errno;
	}
	while (write(report, &err, sizeof err) < 0 && errno == EINTR) {
	}
	_exit(127);
}

// Starts path, its descriptors being only stdin from /dev/null, stdout and stderr to log (truncated)
// and keep's at their numbers; SIGKILLed when the calling thread ends. Returns the pid, or -errno
// of whatever failed up to and including the exec.
JNIEXPORT jint JNICALL Java_dev_nickolaj_pocketnix_engine_qemu_QemuNative_spawn(JNIEnv *env, jclass cls, jstring jpath, jobjectArray jargv, jobjectArray jenvp, jintArray jkeep, jstring jlog) {
	const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
	const char *log = (*env)->GetStringUTFChars(env, jlog, NULL);
	char **argv = strings(env, jargv);
	char **envp = strings(env, jenvp);
	jsize nkeep = (*env)->GetArrayLength(env, jkeep);
	jint *keep = (*env)->GetIntArrayElements(env, jkeep, NULL);
	int report[2] = {-1, -1};
	jint result;
	if (!path || !log || !argv || !envp || !keep) {
		result = -ENOMEM;
	} else if (pipe2(report, O_CLOEXEC) < 0) {
		result = -errno;
	} else {
		pid_t parent = getpid();
		pid_t pid = fork();
		if (pid == 0) child(parent, path, argv, envp, keep, nkeep, log, report[1]);
		if (pid < 0) {
			result = -errno;
		} else {
			close(report[1]);
			report[1] = -1;
			int err = 0;
			ssize_t n;
			do {
				n = read(report[0], &err, sizeof err);
			} while (n < 0 && errno == EINTR);
			if (n == (ssize_t)sizeof err && err) {
				while (waitpid(pid, NULL, 0) < 0 && errno == EINTR) {
				}
				result = -err;
			} else {
				result = pid;
			}
		}
		close(report[0]);
		if (report[1] >= 0) close(report[1]);
	}
	if (keep) (*env)->ReleaseIntArrayElements(env, jkeep, keep, JNI_ABORT);
	free_strings(envp);
	free_strings(argv);
	if (log) (*env)->ReleaseStringUTFChars(env, jlog, log);
	if (path) (*env)->ReleaseStringUTFChars(env, jpath, path);
	return result;
}

// Blocks until pid exits; returns its wait status, or -errno.
JNIEXPORT jint JNICALL Java_dev_nickolaj_pocketnix_engine_qemu_QemuNative_waitFor(JNIEnv *env, jclass cls, jint pid) {
	int status;
	while (waitpid(pid, &status, 0) < 0) {
		if (errno != EINTR) return -errno;
	}
	return status;
}
