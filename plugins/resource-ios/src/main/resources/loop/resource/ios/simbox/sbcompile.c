// Host tool: compiles a Seatbelt profile (text) into compiled kernel bytecode.
// Usage: sbcompile <profile.sb> <out.bin> [KEY VALUE]...
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

struct loop_sb_profile {
  char *builtin;
  unsigned char *data;
  size_t size;
};

int main(int argc, char **argv) {
  if (argc < 3) {
    fprintf(stderr, "usage: %s <profile.sb> <out.bin> [KEY VALUE]...\n", argv[0]);
    return 64;
  }
  void *handle = dlopen("/usr/lib/libsandbox.1.dylib", RTLD_NOW);
  if (!handle) {
    fprintf(stderr, "dlopen libsandbox failed: %s\n", dlerror());
    return 1;
  }
  void *(*create_params)(void) = dlsym(handle, "sandbox_create_params");
  int (*set_param)(void *, const char *, const char *) = dlsym(handle, "sandbox_set_param");
  struct loop_sb_profile *(*compile_string)(const char *, void *, char **) = dlsym(handle, "sandbox_compile_string");
  if (!create_params || !set_param || !compile_string) {
    fprintf(stderr, "missing libsandbox symbols\n");
    return 1;
  }
  void *params = create_params();
  for (int i = 3; i + 1 < argc; i += 2) {
    if (set_param(params, argv[i], argv[i + 1]) != 0) {
      fprintf(stderr, "sandbox_set_param failed for %s\n", argv[i]);
      return 1;
    }
  }
  FILE *in = fopen(argv[1], "rb");
  if (!in) {
    perror(argv[1]);
    return 1;
  }
  static char text[1 << 20];
  size_t n = fread(text, 1, sizeof(text) - 1, in);
  text[n] = '\0';
  fclose(in);

  char *err = NULL;
  struct loop_sb_profile *compiled = compile_string(text, params, &err);
  if (!compiled) {
    fprintf(stderr, "sandbox_compile_string failed: %s\n", err ? err : "unknown error");
    return 1;
  }
  FILE *out = fopen(argv[2], "wb");
  if (!out || fwrite(compiled->data, 1, compiled->size, out) != compiled->size || fclose(out) != 0) {
    perror(argv[2]);
    return 1;
  }
  return 0;
}
