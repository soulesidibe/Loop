// Layer 2 launchd_sim confinement constructor loaded via SIMCTL_CHILD_DYLD_INSERT_LIBRARIES.
// Applies sim_device.sb to launchd_sim, whose profile every process of the simulator inherits (WebKit.Networking included),
// then keeps DYLD_INSERT_LIBRARIES from those processes. The canary below, not the result of the apply, tells whether the
// process is confined. Ends the process when the profile is not in force, so a simulator never boots unconfined.
#include <errno.h>
#include <fcntl.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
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

// CoreSimulator also lists DYLD_INSERT_LIBRARIES in the boot file launchd_sim reads next, the first argument, and launchd_sim
// then gives it to each process in place of the process's own: xcodebuild could not load the tests hosted in an app. Renames
// the key there. The children need no library of Loop's: they inherit the profile.
static void drop_from_boot_file(int argc, char **argv) {
  static const char key[] = "DYLD_INSERT_LIBRARIES";
  static const char unused[] = "LOOP_INSERT_LIBRARIES";
  const size_t length = sizeof(key) - 1;
  if (argc < 2) return;
  const char *name = strrchr(argv[1], '/');
  if (name == NULL || strcmp(name, "/launchd_bootstrap.plist") != 0) return;
  int fd = open(argv[1], O_RDWR | O_NOFOLLOW);
  if (fd < 0) return;
  struct stat st;
  if (fstat(fd, &st) == 0 && st.st_size > (off_t)length) {
    char *text = mmap(NULL, (size_t)st.st_size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (text != MAP_FAILED) {
      for (size_t i = 0; i + length <= (size_t)st.st_size; i++) {
        if (memcmp(text + i, key, length) == 0) memcpy(text + i, unused, length);
      }
      munmap(text, (size_t)st.st_size);
    }
  }
  close(fd);
}

__attribute__((constructor(101)))
static void loop_init_launchd_simbox(int argc, char **argv) {
  struct sb_apply_arg a = {
    loop_sb_bytes,
    (unsigned long long)(loop_sb_end - loop_sb_bytes),
    0,
    0
  };
  (void)raw_mac_syscall("Sandbox", 0, &a);
  // The canary the profile denies, as in simbox_raw.c.
  if (open("/private/etc/shells", O_RDONLY) >= 0 || errno != EPERM) _exit(78);
  drop_from_boot_file(argc, argv);
  unsetenv("DYLD_INSERT_LIBRARIES");
}
