// Layer 2 launchd_sim confinement constructor loaded via SIMCTL_CHILD_DYLD_INSERT_LIBRARIES.
// Applies sim_device.sb to launchd_sim and its simulator helper daemons (including WebKit.Networking),
// then clears DYLD_INSERT_LIBRARIES. A child launchd_sim still starts with it inherits the profile, and the kernel refuses
// the second one, so the canary below, not the result of the apply, tells whether the process is confined. Ends the process when the profile is not in
// force, so a simulator never boots unconfined.
#include <errno.h>
#include <fcntl.h>
#include <stdlib.h>
#include <unistd.h>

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
#else
#error "Unsupported architecture for simbox_launchd.c"
#endif

__attribute__((constructor(101)))
static void loop_init_launchd_simbox(void) {
  struct sb_apply_arg a = {
    loop_sb_bytes,
    (unsigned long long)(loop_sb_end - loop_sb_bytes),
    0,
    0
  };
  (void)raw_mac_syscall("Sandbox", 0, &a);
  // The canary the profile denies, as in simbox_raw.c.
  if (open("/private/etc/shells", O_RDONLY) >= 0 || errno != EPERM) _exit(78);
  unsetenv("DYLD_INSERT_LIBRARIES");
}
