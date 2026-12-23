/*
 * aython.c —— CPython 的 JNI 胶水层
 *
 * 职责只有四个：
 *   1. 起一个 pthread 作为解释器线程，Attach 到 JVM 后初始化 CPython；
 *   2. 在该线程上循环取 Java 侧的「作业」（跑脚本 / 跑代码）并执行；
 *   3. 提供内置模块 _aython，把输出、文件选择器、Tk 事件桥接给 Java；
 *   4. 保证 GIL 永远只被这一个线程持有。
 *
 * Java 侧永远不会直接调 Python。所有 Python 调用都发生在解释器线程上。
 */

#include <jni.h>
#include <Python.h>

#include <android/log.h>
#include <limits.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <errno.h>
#include <string.h>
#include <unistd.h>

#define TAG "aython"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

/* ------------------------------------------------------------------ */
/* 全局状态                                                            */
/* ------------------------------------------------------------------ */

static JavaVM *g_vm = NULL;
static jclass g_cls = NULL;          /* com.hvuv23544.aython.AythonBridge */

static jmethodID m_onStdout = NULL;
static jmethodID m_pollTk = NULL;
static jmethodID m_pickFile = NULL;
static jmethodID m_pickFolder = NULL;
static jmethodID m_msgBox = NULL;
static jmethodID m_screen = NULL;
static jmethodID m_appDir = NULL;
static jmethodID m_nextJob = NULL;
static jmethodID m_completeJob = NULL;

static char g_home[PATH_MAX];
static char g_app[PATH_MAX];
static char g_so[PATH_MAX];

static __thread JNIEnv *t_env = NULL;
static __thread int t_attached = 0;

/* ------------------------------------------------------------------ */
/* JNI 环境                                                            */
/* ------------------------------------------------------------------ */

static JNIEnv *env_get(void) {
  if (t_env) return t_env;
  JNIEnv *env = NULL;
  jint r = (*g_vm)->GetEnv(g_vm, (void **) &env, JNI_VERSION_1_6);
  if (r == JNI_EDETACHED) {
    if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return NULL;
    t_attached = 1;
  } else if (r != JNI_OK) {
    return NULL;
  }
  t_env = env;
  return env;
}

/* ------------------------------------------------------------------ */
/* 字符串转换：一律走 UTF-16，避免 4 字节 UTF-8（emoji）被截断           */
/* ------------------------------------------------------------------ */

static jstring py_to_jstring(JNIEnv *env, PyObject *o) {
  if (!o) return NULL;
  PyObject *u = PyUnicode_Check(o) ? Py_NewRef(o) : PyObject_Str(o);
  if (!u) { PyErr_Clear(); return (*env)->NewStringUTF(env, "<unprintable>"); }
  PyObject *b = PyUnicode_AsEncodedString(u, "utf-16-le", "strict");
  Py_DECREF(u);
  if (!b) { PyErr_Clear(); return (*env)->NewStringUTF(env, "<encode error>"); }
  Py_ssize_t n = PyBytes_GET_SIZE(b);
  jstring js = (*env)->NewString(env, (const jchar *) PyBytes_AS_STRING(b), (jsize) (n / 2));
  Py_DECREF(b);
  return js;
}

static PyObject *jstring_to_py(JNIEnv *env, jstring js) {
  if (!js) Py_RETURN_NONE;
  jsize n = (*env)->GetStringLength(env, js);
  const jchar *chars = (*env)->GetStringChars(env, js, NULL);
  PyObject *r = PyUnicode_DecodeUTF16((const char *) chars, (Py_ssize_t) n * 2, "strict", NULL);
  (*env)->ReleaseStringChars(env, js, chars);
  if (!r) { PyErr_Clear(); Py_RETURN_NONE; }
  return r;
}

static void call_str_void(jmethodID mid, PyObject *o) {
  JNIEnv *env = env_get();
  if (!env || !mid || !g_cls) return;
  jstring s = py_to_jstring(env, o);
  if (!s) return;
  (*env)->CallStaticVoidMethod(env, g_cls, mid, s);
  (*env)->DeleteLocalRef(env, s);
  if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}

static PyObject *call_str_return(jmethodID mid) {
  JNIEnv *env = env_get();
  if (!env || !mid || !g_cls) Py_RETURN_NONE;
  jstring s = (jstring) (*env)->CallStaticObjectMethod(env, g_cls, mid);
  if ((*env)->ExceptionCheck(env)) {
    (*env)->ExceptionClear(env);
    Py_RETURN_NONE;
  }
  if (!s) Py_RETURN_NONE;
  PyObject *r = jstring_to_py(env, s);
  (*env)->DeleteLocalRef(env, s);
  return r;
}

/* ------------------------------------------------------------------ */
/* 内置模块 _aython                                                    */
/* ------------------------------------------------------------------ */

static PyObject *pt_write(PyObject *self, PyObject *args) {
  PyObject *o;
  if (!PyArg_ParseTuple(args, "O", &o)) return NULL;
  call_str_void(m_onStdout, o);
  Py_RETURN_NONE;
}

static PyObject *pt_flush(PyObject *self, PyObject *args) {
  (void) self; (void) args;
  Py_RETURN_NONE;
}

static PyObject *pt_tk_push(PyObject *self, PyObject *args) {
  PyObject *o;
  if (!PyArg_ParseTuple(args, "O", &o)) return NULL;
  JNIEnv *env = env_get();
  if (env && g_cls) {
    jclass bridge = (*env)->FindClass(env, "com/hvuv23544/aython/AythonBridge");
    if (!bridge) {
      (*env)->ExceptionClear(env);
      Py_RETURN_NONE;
    }
    jmethodID mid = (*env)->GetStaticMethodID(env, bridge, "pushTkEvent", "(Ljava/lang/String;)V");
    if (mid) {
      jstring s = py_to_jstring(env, o);
      (*env)->CallStaticVoidMethod(env, bridge, mid, s);
      (*env)->DeleteLocalRef(env, s);
      if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    } else {
      (*env)->ExceptionClear(env);
    }
    (*env)->DeleteLocalRef(env, bridge);
  }
  Py_RETURN_NONE;
}

/* 阻塞等一个 GUI 事件；等待期间释放 GIL，让 Java 线程正常跑 */
static PyObject *pt_tk_wait(PyObject *self, PyObject *args) {
  int ms = 0;
  if (!PyArg_ParseTuple(args, "|i", &ms)) return NULL;
  JNIEnv *env = env_get();
  if (!env || !m_pollTk || !g_cls) Py_RETURN_NONE;

  jstring s = NULL;
  Py_BEGIN_ALLOW_THREADS
  s = (jstring) (*env)->CallStaticObjectMethod(env, g_cls, m_pollTk, (jint) ms);
  Py_END_ALLOW_THREADS

  if ((*env)->ExceptionCheck(env)) {
    (*env)->ExceptionClear(env);
    Py_RETURN_NONE;
  }
  if (!s) Py_RETURN_NONE;
  PyObject *r = jstring_to_py(env, s);
  (*env)->DeleteLocalRef(env, s);
  return r;
}

static PyObject *pt_pick_file(PyObject *self, PyObject *args) {
  (void) self; (void) args;
  return call_str_return(m_pickFile);
}

static PyObject *pt_pick_folder(PyObject *self, PyObject *args) {
  (void) self; (void) args;
  return call_str_return(m_pickFolder);
}

static PyObject *pt_msgbox(PyObject *self, PyObject *args) {
  PyObject *t, *m;
  if (!PyArg_ParseTuple(args, "OO", &t, &m)) return NULL;
  JNIEnv *env = env_get();
  if (!env || !m_msgBox || !g_cls) Py_RETURN_NONE;
  jstring a = py_to_jstring(env, t);
  jstring b = py_to_jstring(env, m);
  (*env)->CallStaticVoidMethod(env, g_cls, m_msgBox, a, b);
  if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
  if (a) (*env)->DeleteLocalRef(env, a);
  if (b) (*env)->DeleteLocalRef(env, b);
  Py_RETURN_NONE;
}

static PyObject *pt_screen(PyObject *self, PyObject *args) {
  (void) self; (void) args;
  return call_str_return(m_screen);
}

static PyObject *pt_app_dir(PyObject *self, PyObject *args) {
  (void) self; (void) args;
  PyObject *r = call_str_return(m_appDir);
  if (r == Py_None) {
    Py_DECREF(r);
    return PyUnicode_FromString(g_app);
  }
  return r;
}

static PyMethodDef aython_methods[] = {
    {"write", pt_write, METH_VARARGS, "输出到终端"},
    {"flush", pt_flush, METH_NOARGS, "空实现，给 io 接口凑数"},
    {"tk_push", pt_tk_push, METH_VARARGS, "把窗口描述推给 Java"},
    {"tk_wait", pt_tk_wait, METH_VARARGS, "阻塞等一个 GUI 事件"},
    {"pick_file", pt_pick_file, METH_NOARGS, "系统文件选择器"},
    {"pick_folder", pt_pick_folder, METH_NOARGS, "系统文件夹选择器"},
    {"messagebox", pt_msgbox, METH_VARARGS, "系统消息框"},
    {"screen", pt_screen, METH_NOARGS, "屏幕尺寸与密度"},
    {"app_dir", pt_app_dir, METH_NOARGS, "应用目录绝对路径"},
    {NULL, NULL, 0, NULL}};

static struct PyModuleDef aython_module = {
    PyModuleDef_HEAD_INIT, "_aython", "Aython 宿主桥接", -1, aython_methods,
    NULL, NULL, NULL, NULL};

static PyObject *PyInit__aython(void) { return PyModule_Create(&aython_module); }

/* ------------------------------------------------------------------ */
/* 作业执行                                                            */
/* ------------------------------------------------------------------ */

static void set_argv(const char *path, const char *args) {
  PyObject *sys = PyImport_ImportModule("sys");
  if (!sys) { PyErr_Clear(); return; }
  PyObject *list = PyList_New(0);
  if (path && *path) PyList_Append(list, PyUnicode_FromString(path));
  if (args && *args) {
    char *dup = strdup(args);
    char *p = dup;
    while (p && *p) {
      char *sep = strchr(p, '\x01');
      if (sep) *sep = '\0';
      PyList_Append(list, PyUnicode_DecodeFSDefault(p));
      if (!sep) break;
      p = sep + 1;
    }
    free(dup);
  }
  PyObject_SetAttrString(sys, "argv", list);
  Py_DECREF(list);
  Py_DECREF(sys);
}

/* 把脚本所在目录插到 sys.path[0]，让同目录的模块能被 import */
static void add_script_dir(const char *path) {
  const char *slash = strrchr(path, '/');
  if (!slash) return;
  char dir[PATH_MAX];
  size_t n = (size_t) (slash - path);
  if (n >= sizeof(dir)) return;
  memcpy(dir, path, n);
  dir[n] = '\0';
  PyObject *sys = PyImport_ImportModule("sys");
  if (!sys) { PyErr_Clear(); return; }
  PyObject *p = PyObject_GetAttrString(sys, "path");
  if (p && PyList_Check(p)) PyList_Insert(p, 0, PyUnicode_FromString(dir));
  Py_XDECREF(p);
  Py_DECREF(sys);
}

static int run_source(const char *src, const char *filename) {
  PyObject *globals = PyDict_New();
  if (!globals) return 1;
  PyDict_SetItemString(globals, "__name__", PyUnicode_FromString("__main__"));
  PyDict_SetItemString(globals, "__file__", PyUnicode_FromString(filename));
  PyDict_SetItemString(globals, "__builtins__", PyEval_GetBuiltins());
  PyDict_SetItemString(globals, "__doc__", Py_None);

  PyObject *code = Py_CompileStringExFlags(src, filename, Py_file_input, NULL, -1);
  if (!code) {
    PyErr_Print();
    Py_DECREF(globals);
    return 1;
  }
  PyObject *r = PyEval_EvalCode(code, globals, globals);
  Py_DECREF(code);
  Py_DECREF(globals);
  if (!r) {
    if (PyErr_Occurred()) PyErr_Print();
    return 1;
  }
  Py_DECREF(r);
  return 0;
}

static char *read_all(const char *path) {
  FILE *f = fopen(path, "rb");
  if (!f) return NULL;
  if (fseek(f, 0, SEEK_END) != 0) { fclose(f); return NULL; }
  long n = ftell(f);
  if (n < 0 || n > (64L << 20)) { fclose(f); return NULL; }
  rewind(f);
  char *buf = (char *) malloc((size_t) n + 1);
  if (!buf) { fclose(f); return NULL; }
  size_t got = fread(buf, 1, (size_t) n, f);
  fclose(f);
  buf[got] = '\0';
  return buf;
}

static int do_run(const char *path, const char *args) {
  char *src = read_all(path);
  if (!src) {
    char msg[PATH_MAX + 64];
    snprintf(msg, sizeof(msg), "[!] 读不到脚本：%s\n", path);
    call_str_void(m_onStdout, PyUnicode_FromString(msg));
    return 1;
  }
  set_argv(path, args);
  add_script_dir(path);
  int rc = run_source(src, path);
  free(src);
  return rc;
}

/* ------------------------------------------------------------------ */
/* 解释器线程                                                          */
/* ------------------------------------------------------------------ */

static char *jstr_dup(JNIEnv *env, jstring s, char *buf, size_t cap) {
  buf[0] = '\0';
  if (!s) return buf;
  const char *u = (*env)->GetStringUTFChars(env, s, NULL);
  if (u) {
    snprintf(buf, cap, "%s", u);
    (*env)->ReleaseStringUTFChars(env, s, u);
  }
  return buf;
}

static void *interp_main(void *arg) {
  (void) arg;
  JNIEnv *env = env_get();
  if (!env) { LOGE("attach 失败"); return NULL; }

  wchar_t *whome = Py_DecodeLocale(g_home, NULL);
  PyConfig config;
  PyConfig_InitIsolatedConfig(&config);
  config.home = whome;
  config.write_bytecode = 0;
  config.install_signal_handlers = 0;   /* Android 上交给 JVM */
  config.use_environment = 0;
  config.site_import = 1;
  config.user_site_directory = 0;
  config.parse_argv = 0;
  config.buffered_stdio = 0;

  PyStatus status = Py_InitializeFromConfig(&config);
  if (PyStatus_Exception(status)) {
    char msg[512];
    snprintf(msg, sizeof(msg), "[!] Python 初始化失败：%s\n",
             status.err_msg ? status.err_msg : "unknown");
    call_str_void(m_onStdout, PyUnicode_FromString(msg));
    PyConfig_Clear(&config);
    return NULL;
  }
  PyConfig_Clear(&config);
  LOGI("python 已初始化，home=%s", g_home);

  /* 工作目录固定在应用目录。
     否则 cwd 是 "/"，脚本里 os.listdir(".") 直接 Permission denied —— 普通应用
     连列根目录的权限都没有。顺便把 HOME/PWD 补进 os.environ（isolated config
     不读环境变量，os.path.expanduser("~") 会拿不到东西）。 */
  if (g_home[0] && chdir(g_home) != 0) {
    LOGE("chdir(%s) 失败：%s", g_home, strerror(errno));
  }

  /* 应用目录与 so 目录进 sys.path */
  PyRun_SimpleString("import sys, os");
  PyObject *sys = PyImport_ImportModule("sys");
  PyObject *path = sys ? PyObject_GetAttrString(sys, "path") : NULL;
  if (path && PyList_Check(path)) {
    PyList_Insert(path, 0, PyUnicode_DecodeFSDefault(g_app));
  }
  Py_XDECREF(path);
  Py_XDECREF(sys);

  /* 标准库 zip 与 site-packages 明确插进 sys.path，不依赖默认路径推导。
     版本号从 patchlevel.h 里取，换 Python 小版本不用改这里。 */
  {
    char code[1024];
    snprintf(code, sizeof(code),
             "import sys, os\n"
             "_mm = '%d.%d'\n"
             "_sp = sys.prefix + '/lib/python' + _mm + '/site-packages'\n"
             "_zp = sys.prefix + '/lib/python' + _mm.replace('.', '') + '.zip'\n"
             "for _p in (_sp, _zp):\n"
             "    if os.path.exists(_p) and _p not in sys.path: sys.path.insert(0, _p)\n",
             PY_MAJOR_VERSION, PY_MINOR_VERSION);
    if (PyRun_SimpleString(code) != 0) PyErr_Clear();
  }

  if (PyRun_SimpleString(
          "import os\n"
          "os.environ.setdefault('HOME', os.getcwd())\n"
          "os.environ.setdefault('PWD', os.getcwd())\n") != 0) {
    PyErr_Clear();
  }

  /* stdout/stderr 重定向 + Tk 兼容层就绪 */
  if (PyRun_SimpleString("import boot") != 0) {
    PyErr_Print();
  }

  while (1) {
    jobjectArray arr = NULL;
    Py_BEGIN_ALLOW_THREADS
    arr = (jobjectArray) (*env)->CallStaticObjectMethod(env, g_cls, m_nextJob);
    Py_END_ALLOW_THREADS

    if ((*env)->ExceptionCheck(env)) {
      (*env)->ExceptionDescribe(env);
      (*env)->ExceptionClear(env);
      break;
    }
    if (!arr) break;

    jsize n = (*env)->GetArrayLength(env, arr);
    if (n < 4) { (*env)->DeleteLocalRef(env, arr); continue; }

    char kind[32], path[PATH_MAX], args[8192], ids[32];
    jstr_dup(env, (jstring) (*env)->GetObjectArrayElement(env, arr, 0), kind, sizeof(kind));
    jstr_dup(env, (jstring) (*env)->GetObjectArrayElement(env, arr, 1), path, sizeof(path));
    jstr_dup(env, (jstring) (*env)->GetObjectArrayElement(env, arr, 2), args, sizeof(args));
    jstr_dup(env, (jstring) (*env)->GetObjectArrayElement(env, arr, 3), ids, sizeof(ids));
    (*env)->DeleteLocalRef(env, arr);

    if (strcmp(kind, "quit") == 0) break;

    int rc = 0;
    if (strcmp(kind, "run") == 0) {
      rc = do_run(path, args);
    } else if (strcmp(kind, "code") == 0) {
      set_argv("python", "");
      rc = run_source(path, "<aython>");
    }

    /* 脚本可能改过 stdout；每轮都重新绑一遍 */
    if (PyRun_SimpleString("import boot; boot.reset()") != 0) PyErr_Clear();

    (*env)->CallStaticVoidMethod(env, g_cls, m_completeJob, (jint) atoi(ids), (jint) rc);
    if ((*env)->ExceptionCheck(env)) {
      (*env)->ExceptionDescribe(env);
      (*env)->ExceptionClear(env);
    }
  }

  LOGI("解释器线程退出");
  Py_FinalizeEx();
  if (t_attached) (*g_vm)->DetachCurrentThread(g_vm);
  t_env = NULL;
  return NULL;
}

/* ------------------------------------------------------------------ */
/* JNI 入口                                                            */
/* ------------------------------------------------------------------ */

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
  (void) reserved;
  g_vm = vm;
  return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL
Java_com_hvuv23544_aython_AythonBridge_nativeInit(JNIEnv *env, jclass cls, jstring home,
                                         jstring appDir, jstring soDir) {
  g_cls = (jclass) (*env)->NewGlobalRef(env, cls);
  jstr_dup(env, home, g_home, sizeof(g_home));
  jstr_dup(env, appDir, g_app, sizeof(g_app));
  jstr_dup(env, soDir, g_so, sizeof(g_so));

  m_onStdout = (*env)->GetStaticMethodID(env, cls, "onStdout", "(Ljava/lang/String;)V");
  m_pollTk = (*env)->GetStaticMethodID(env, cls, "pollTkEvent", "(I)Ljava/lang/String;");
  m_pickFile = (*env)->GetStaticMethodID(env, cls, "pickFile", "()Ljava/lang/String;");
  m_pickFolder = (*env)->GetStaticMethodID(env, cls, "pickFolder", "()Ljava/lang/String;");
  m_msgBox = (*env)->GetStaticMethodID(env, cls, "messageBox",
                                       "(Ljava/lang/String;Ljava/lang/String;)V");
  m_screen = (*env)->GetStaticMethodID(env, cls, "screenInfo", "()Ljava/lang/String;");
  m_appDir = (*env)->GetStaticMethodID(env, cls, "appDirPath", "()Ljava/lang/String;");
  m_nextJob = (*env)->GetStaticMethodID(env, cls, "nextJob", "()[Ljava/lang/String;");
  m_completeJob = (*env)->GetStaticMethodID(env, cls, "completeJob", "(II)V");

  t_env = env;
  PyImport_AppendInittab("_aython", PyInit__aython);
}

JNIEXPORT void JNICALL
Java_com_hvuv23544_aython_AythonBridge_nativeStart(JNIEnv *env, jclass cls) {
  (void) env; (void) cls;
  pthread_t th;
  pthread_attr_t attr;
  pthread_attr_init(&attr);
  pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
  pthread_attr_setstacksize(&attr, 16 * 1024 * 1024);  /* 深递归脚本别把栈打爆 */
  if (pthread_create(&th, &attr, interp_main, NULL) != 0) {
    LOGE("pthread_create 失败");
  }
  pthread_attr_destroy(&attr);
}

/* 下面三个是给「将来直接在 native 里跑」留的口子，目前 Job 队列是主路径 */
JNIEXPORT jint JNICALL
Java_com_hvuv23544_aython_AythonBridge_nativeRunFile(JNIEnv *env, jclass cls, jstring path,
                                            jobjectArray argv, jint jobId) {
  (void) env; (void) cls; (void) path; (void) argv; (void) jobId;
  return -1;
}

JNIEXPORT jint JNICALL
Java_com_hvuv23544_aython_AythonBridge_nativeRunCode(JNIEnv *env, jclass cls, jstring code,
                                            jint jobId) {
  (void) env; (void) cls; (void) code; (void) jobId;
  return -1;
}

static int pending_interrupt(void *arg) {
  (void) arg;
  PyErr_SetInterrupt();
  return 0;
}

JNIEXPORT void JNICALL
Java_com_hvuv23544_aython_AythonBridge_nativeInterrupt(JNIEnv *env, jclass cls) {
  (void) env; (void) cls;
  Py_AddPendingCall(pending_interrupt, NULL);
}

/* ------------------------------------------------------------------ */
/* 音频泵：ffmpeg 的 stdout（裸 PCM）→ AudioTrack                       */
/*                                                                     */
/* 「播放音乐，把音频通过 JNI 导向 AudioTrack」就落在这里：Java 侧建好    */
/* AudioTrack、把 ffmpeg 的 stdout 包成 InputStream 递进来，native 开一个 */
/* 线程，两端都用 JNI 调：先 InputStream.read(byte[]) 取 PCM，再           */
/* AudioTrack.write(byte[],int,int) 推给硬件。write 阻塞，天然控速。      */
/* ------------------------------------------------------------------ */

static pthread_t g_audio_th;
static volatile int g_audio_run = 0;
static jobject g_audio_track = NULL;
static jobject g_audio_in = NULL;

static void *audio_pump(void *arg) {
  (void) arg;
  JNIEnv *env = env_get();
  if (!env) { LOGE("audio: AttachCurrentThread 失败"); return NULL; }

  jobject track = g_audio_track, in = g_audio_in;
  jclass cls_in = (*env)->GetObjectClass(env, in);
  jclass cls_tr = (*env)->GetObjectClass(env, track);
  jmethodID m_read = (*env)->GetMethodID(env, cls_in, "read", "([B)I");
  jmethodID m_write = (*env)->GetMethodID(env, cls_tr, "write", "([BII)I");
  jmethodID m_flush = (*env)->GetMethodID(env, cls_tr, "flush", "()V");

  const int CHUNK = 8192;
  jbyteArray arr = (m_read && m_write) ? (*env)->NewByteArray(env, CHUNK) : NULL;
  long total = 0;

  while (arr && g_audio_run) {
    jint n = (*env)->CallIntMethod(env, in, m_read, arr);
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); break; }
    if (n <= 0) break;
    (*env)->CallIntMethod(env, track, m_write, arr, (jint) 0, n);
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); break; }
    total += n;
  }

  if (arr) {
    if (m_flush) (*env)->CallVoidMethod(env, track, m_flush);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    (*env)->DeleteLocalRef(env, arr);
  }
  g_audio_run = 0;
  LOGI("audio: 泵结束，共 %ld 字节", total);
  return NULL;
}

JNIEXPORT void JNICALL
Java_com_hvuv23544_aython_AythonBridge_nativeAudioStop(JNIEnv *env, jclass cls);

JNIEXPORT void JNICALL
Java_com_hvuv23544_aython_AythonBridge_nativeAudioPump(JNIEnv *env, jclass cls, jobject track,
                                              jobject in, jint bufBytes) {
  (void) cls; (void) bufBytes;
  Java_com_hvuv23544_aython_AythonBridge_nativeAudioStop(env, cls);

  g_audio_track = (*env)->NewGlobalRef(env, track);
  g_audio_in = (*env)->NewGlobalRef(env, in);
  g_audio_run = 1;

  pthread_attr_t attr;
  pthread_attr_init(&attr);
  pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
  pthread_attr_setstacksize(&attr, 512 * 1024);
  if (pthread_create(&g_audio_th, &attr, audio_pump, NULL) != 0) {
    LOGE("audio: pthread_create 失败");
    g_audio_run = 0;
  }
  pthread_attr_destroy(&attr);
}

JNIEXPORT void JNICALL
Java_com_hvuv23544_aython_AythonBridge_nativeAudioStop(JNIEnv *env, jclass cls) {
  (void) cls;
  g_audio_run = 0;
  if (g_audio_track) {
    (*env)->DeleteGlobalRef(env, g_audio_track);
    g_audio_track = NULL;
  }
  if (g_audio_in) {
    (*env)->DeleteGlobalRef(env, g_audio_in);
    g_audio_in = NULL;
  }
}
