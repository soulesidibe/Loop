// Self-confining Seatbelt constructor injected into every staged Mach-O (Layer 1).
// Zero external symbol imports (no libc calls): applies compiled Seatbelt bytecode via raw
// SYS___mac_syscall("Sandbox", 0, ...), then verifies active enforcement by opening the denied
// canary path /private/etc/shells via raw SYS_open and requiring EPERM (1). Fails closed with
// exit code 78 + trap if confinement is not active.
__asm__(
  ".section __TEXT,__const\n"
  ".align 3\n"
  "_loop_sb_bytes:\n"
  ".incbin \"" PROFILE_BIN "\"\n"
  "_loop_sb_end:\n"
);

extern const unsigned char loop_sb_bytes[];
extern const unsigned char loop_sb_end[];

struct sb_apply_arg {
  const void *data;
  unsigned long long size;
  const char *ext;
  unsigned long long ext_size;
};

#if defined(__aarch64__)
static inline long raw_mac_syscall(const char *policy, int call, void *arg) {
  register const char *x0 __asm__("x0") = policy;
  register long x1 __asm__("x1") = call;
  register void *x2 __asm__("x2") = arg;
  register long x16 __asm__("x16") = 381;
  long err = 0;
  __asm__ volatile(
    "svc #0x80\n"
    "cset %0, cs\n"
    : "=r"(err), "+r"(x0)
    : "r"(x1), "r"(x2), "r"(x16)
    : "cc", "memory"
  );
  return err ? (long)x0 : 0;
}

static inline long raw_open_err(const char *path, int flags) {
  register const char *x0 __asm__("x0") = path;
  register long x1 __asm__("x1") = flags;
  register long x2 __asm__("x2") = 0;
  register long x16 __asm__("x16") = 5;
  long err = 0;
  __asm__ volatile(
    "svc #0x80\n"
    "cset %0, cs\n"
    : "=r"(err), "+r"(x0)
    : "r"(x1), "r"(x2), "r"(x16)
    : "cc", "memory"
  );
  return err ? (long)x0 : 0;
}

static inline void raw_exit_fail(int code) {
  register long x0 __asm__("x0") = code;
  register long x16 __asm__("x16") = 1;
  __asm__ volatile("svc #0x80\nbrk #0\n" : : "r"(x0), "r"(x16) : "memory");
  __builtin_unreachable();
}
#elif defined(__x86_64__)
static inline long raw_mac_syscall(const char *policy, int call, void *arg) {
  long ret;
  unsigned char cf = 0;
  __asm__ volatile(
    "syscall\n"
    "setc %1\n"
    : "=a"(ret), "=q"(cf)
    : "a"(0x200017dL), "D"(policy), "S"((long)call), "d"(arg)
    : "rcx", "r11", "cc", "memory"
  );
  return cf ? ret : 0;
}

static inline long raw_open_err(const char *path, int flags) {
  long ret;
  unsigned char cf = 0;
  __asm__ volatile(
    "syscall\n"
    "setc %1\n"
    : "=a"(ret), "=q"(cf)
    : "a"(0x2000005L), "D"(path), "S"((long)flags), "d"(0L)
    : "rcx", "r11", "cc", "memory"
  );
  return cf ? ret : 0;
}

static inline void raw_exit_fail(int code) {
  __asm__ volatile(
    "syscall\n"
    "ud2\n"
    :
    : "a"(0x2000001L), "D"((long)code)
    : "rcx", "r11", "memory"
  );
  __builtin_unreachable();
}
#else
#error "Unsupported architecture for simbox_raw.c"
#endif

__attribute__((constructor(101)))
static void loop_apply_simbox(void) {
  struct sb_apply_arg a = {
    loop_sb_bytes,
    (unsigned long long)(loop_sb_end - loop_sb_bytes),
    0,
    0
  };
  (void)raw_mac_syscall("Sandbox", 0, &a);
  // Require active confinement (either applied here or inherited from launchd_sim): EPERM == 1.
  if (raw_open_err("/private/etc/shells", 0) != 1) {
    raw_exit_fail(78);
  }
}
