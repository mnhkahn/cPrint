/* JNI wrapper exposing the compiled brlaser filter under the same
 * doExec/doWait/doDestroy protocol the app's NativeDriver expects.
 * doExec forks a child that runs the filter with three pipes wired to
 * stdin/stdout/stderr; the parent returns the fds and a pid handle. */
#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <signal.h>
#include <errno.h>
#include <sys/wait.h>

extern int brlaser_main(int argc, char *argv[]);

static pid_t g_pid = 0;
static int g_stdin_w = -1;
static int g_stdout_r = -1;
static int g_stderr_r = -1;

static char *jstring_to_cstr(JNIEnv *env, jstring str) {
  if (str == NULL) return NULL;
  const char *utf = (*env)->GetStringUTFChars(env, str, NULL);
  if (utf == NULL) return NULL;
  char *copy = strdup(utf);
  (*env)->ReleaseStringUTFChars(env, str, utf);
  return copy;
}

JNIEXPORT jlong JNICALL
Java_com_nokoprint_core_DrvWrapper_1brlaser_doExec(
    JNIEnv *env, jobject thiz, jobjectArray argv, jobjectArray envPairs,
    jstring libDir, jintArray outFds) {
  (void)thiz;
  (void)libDir;

  int argc = argv ? (*env)->GetArrayLength(env, argv) : 0;
  char **cargv = calloc((size_t)argc + 1, sizeof(char *));
  for (int i = 0; i < argc; i++) {
    cargv[i] = jstring_to_cstr(env, (jstring)(*env)->GetObjectArrayElement(env, argv, i));
  }

  int envPairsLen = envPairs ? (*env)->GetArrayLength(env, envPairs) : 0;
  char **cenv = calloc((size_t)envPairsLen / 2 + 2, sizeof(char *));
  int envCount = 0;
  for (int i = 0; i + 1 < envPairsLen; i += 2) {
    char *key = jstring_to_cstr(env, (jstring)(*env)->GetObjectArrayElement(env, envPairs, i));
    char *value = jstring_to_cstr(env, (jstring)(*env)->GetObjectArrayElement(env, envPairs, i + 1));
    if (key && value) {
      size_t n = strlen(key) + strlen(value) + 2;
      cenv[envCount] = malloc(n);
      snprintf(cenv[envCount], n, "%s=%s", key, value);
      envCount++;
    }
    free(key);
    free(value);
  }
  cenv[envCount] = NULL;

  int in_pipe[2], out_pipe[2], err_pipe[2];
  if (pipe(in_pipe) || pipe(out_pipe) || pipe(err_pipe)) {
    return 0;
  }

  fflush(NULL);
  pid_t pid = fork();
  if (pid < 0) return 0;
  if (pid == 0) {
    /* Child: run the filter against the pipes. */
    dup2(in_pipe[0], STDIN_FILENO);
    dup2(out_pipe[1], STDOUT_FILENO);
    dup2(err_pipe[1], STDERR_FILENO);
    close(in_pipe[0]); close(in_pipe[1]);
    close(out_pipe[0]); close(out_pipe[1]);
    close(err_pipe[0]); close(err_pipe[1]);
    signal(SIGTERM, SIG_DFL);
    environ = cenv;
    int code = brlaser_main(argc, cargv);
    _exit(code);
  }

  /* Parent: keep the app-side ends. */
  close(in_pipe[0]);
  close(out_pipe[1]);
  close(err_pipe[1]);
  g_pid = pid;
  g_stdin_w = in_pipe[1];
  g_stdout_r = out_pipe[0];
  g_stderr_r = err_pipe[0];

  for (int i = 0; i < argc; i++) free(cargv[i]);
  free(cargv);
  for (int i = 0; i < envCount; i++) free(cenv[i]);
  free(cenv);

  if (outFds != NULL) {
    jint fds[3] = { g_stdin_w, g_stdout_r, g_stderr_r };
    (*env)->SetIntArrayRegion(env, outFds, 0, 3, fds);
  }
  return (jlong)pid;
}

JNIEXPORT jint JNICALL
Java_com_nokoprint_core_DrvWrapper_1brlaser_doWait(JNIEnv *env, jobject thiz, jlong handle) {
  (void)env; (void)thiz;
  pid_t pid = (pid_t)handle;
  if (pid <= 0) return -1;
  int status = 0;
  while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
  if (WIFEXITED(status)) return WEXITSTATUS(status);
  if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
  return -1;
}

JNIEXPORT void JNICALL
Java_com_nokoprint_core_DrvWrapper_1brlaser_doDestroy(JNIEnv *env, jobject thiz, jlong handle) {
  (void)env; (void)thiz;
  pid_t pid = (pid_t)handle;
  if (pid > 0) {
    kill(pid, SIGKILL);
    int status = 0;
    while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
  }
  if (g_stdin_w >= 0) { close(g_stdin_w); g_stdin_w = -1; }
  if (g_stdout_r >= 0) { close(g_stdout_r); g_stdout_r = -1; }
  if (g_stderr_r >= 0) { close(g_stderr_r); g_stderr_r = -1; }
  g_pid = 0;
}
