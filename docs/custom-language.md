# Set up a language that Loop does not know

`loop init` knows some build tools, such as Gradle, npm and Swift packages. The test guards know some languages by name. You can use any other language or tool with the same version of Loop. All of its setup is in `WORKFLOW.md`.

There are four parts. Only the first one is required:

1. [The check command](#1-the-check-command)
2. [The cache and the package hosts](#2-the-cache-and-the-package-hosts)
3. [A tool in your home folder](#3-a-tool-in-your-home-folder)
4. [The test patterns](#4-the-test-patterns)

Then [test the setup](#5-test-the-setup). For complete files, see the examples for [Zig](#zig) and [Elixir](#elixir).

## What `loop init` does for you

Run `loop init` in a terminal, in the folder of your project. When it does not know the tool, it asks two more questions after the check command:

```text
Check command, which builds and tests the project [none found, a placeholder that fails until you set it]: zig build test
Loop does not know the build tool of this project. Two questions for its sandbox follow, Return skips each.
Package hosts the build downloads from, such as registry.example.com:443, separated by commas [none]: codeberg.org:443
Cache variable of the tool, such as TOOL_CACHE_DIR, to give it a folder of its own [none]: ZIG_GLOBAL_CACHE_DIR
```

Zig needs one more step when the project has packages, see [the example](#zig).

An empty answer is always safe. You can add the part to `WORKFLOW.md` later.

`loop init` also opens the folder of the tool when it is in your home folder. When it finds no test that Loop can read, it writes an example of the test patterns as a comment. Its last lines name each part that you did not set up.

At the end, `loop init` asks about auto merge on macOS. If you agree and Loop reads no test, auto merge is held. Each result waits for you until you set up [the test patterns](#4-the-test-patterns). Then [protect your build file](#protect-your-build-file).

`loop init --yes` asks nothing and writes no example. On macOS, it turns on auto merge, unless you add `--no-auto-merge` or `loop init` [had to guess](../README.md#the-auto-merge-question). It also asks nothing more when its input is not a terminal. On Linux, there is no sandbox, so parts 2 and 3 do not apply.

## 1. The check command

The check command builds the project and runs its tests. Loop runs it in the workspace of the issue with `sh -c`, and it passes on exit 0.

```yaml
kinds:
  code:
    verify:
      checks:
        - { type: command, run: "zig build test" }
```

A workspace is a new clone. So the command must also install the dependencies, for example `mix deps.get && mix test`. If the project has a lock file, use the option of your tool that does not change this file.

**Without this part:** the check is a placeholder that always fails. Loop delivers no result.

## 2. The cache and the package hosts

On macOS, the agent and the checks run in a sandbox. The sandbox has two effects on a build tool:

- **The network is closed.** During an attempt, the tool reaches only the hosts of `sandbox.network.allow`. It reaches them through a proxy of Loop, which the tool must read from `HTTPS_PROXY`.
- **Your home folder is closed.** The tool cannot use its usual cache there.

Loop runs the check again after the attempt, in some cases with no network. This check needs the packages that the attempt downloaded. They must be in a cache folder that both can use.

```yaml
sandbox:
  kind: seatbelt
  env:
    ZIG_GLOBAL_CACHE_DIR: ~/.zig-loop   # the variable that your tool reads
  writable:
    - ~/.zig-loop                       # the same folder
  network:
    allow:
      - codeberg.org:443                # the hosts of your packages
```

**The cache.** Find the variable that names the cache folder of your tool, in the documentation of the tool. In `loop init`, give the name of this variable. Loop then uses a new folder, such as `~/.zig-loop` for `ZIG_GLOBAL_CACHE_DIR`.

- To use another folder, write `ZIG_GLOBAL_CACHE_DIR=~/caches/zig`.
- For more than one variable, put a comma between them: `MIX_HOME, HEX_HOME`.
- If a tool gets its cache folder from an option, put the option in the check command, with the full path. Add the folder to `writable` yourself. Do not use `~` in the command: the home folder of the agent is not your home folder.

Do not use the folder of your own cache. An agent can write in this folder, and your own tools can run code from it. `loop init` refuses your home folder, the folder of the project, and a folder that can hold a login.

**The hosts.** Write each host as `name:443`. Open only the hosts that your packages come from. If you open `github.com`, an agent can reach any public repository there.

**A tool that cannot use a proxy.** The download then fails, but `loop trace` shows no refused host. In the check command, get the packages with `curl`, which can use a proxy. Then give them to the tool. The [Zig example](#zig) does this.

**Without this part:** a project with no dependencies can still work. With dependencies, the download fails, and the check fails. `loop trace <issue>` shows each host that the sandbox refused.

## 3. A tool in your home folder

The sandbox also closes the folders where a version manager installs a tool. Open these folders for reading with `sandbox.read_home`:

```yaml
sandbox:
  kind: seatbelt
  read_home:
    - ~/tools/zig
```

`loop init` does this for the first command of your check, when the `PATH` finds it in your home folder. It opens the folder of the tool, the folder of its real file, and the `lib` folder next to a `bin` folder.

Do these steps yourself for a tool that starts another tool, such as Elixir and Erlang:

1. Run `command -v erl`, then `realpath "$(command -v erl)"`.
2. Add the installation folder that you find to `read_home`.
3. If the command is a shim of a version manager, such as asdf or mise, put the real `bin` folder on the `PATH` of the shell that starts `loop run`.

Never open a folder that holds a login, such as `~/.config` or `~/.aws`. `loop init` does not open such a folder. It also does not open the home folder itself, and it tells you to move the tool.

**Without this part:** a tool outside your home folder works, for example from `/usr/local/bin` or `/opt/homebrew`. For a tool in your home folder, the check fails, and `loop show` records a `sandbox_denied` on its path.

## 4. The test patterns

The test guards refute a result that deletes tests, skips tests or weakens assertions. For a language that Loop knows, its name is enough: `languages: [python]`. The [list of these languages](spec-decisions.md#the-languages-a-workflow-names-in-guardslanguages-extension) is in the decisions.

On macOS, `loop init` counts the tests in the files that git tracks. When it finds tests in the languages that Loop knows, it turns on the guards for these languages. The guards then read no test of another language, until you add it. When you add tests in another language that Loop knows, `loop doctor` and `loop run` warn you. For a language that Loop does not know, there is no warning.

For any other language, describe its tests. When `loop init` finds no test, it writes the example below as a comment. To use it:

1. Change the patterns.
2. Remove the first `#` of each line of the example. On macOS, start at `#deny:`, because `guards:` is already a setting. On Linux, start at `#guards:`.

The result looks like this. On macOS, `guards` also has `base` and `protect`:

```yaml
kinds:
  code:
    verify:
      checks:
        - { type: command, run: "zig build test" }
      guards:
        deny: [deleted_tests, added_skips, weaker_assertions]
        languages:
          - name: my-language
            files: ["test/**/*.ext", "**/*_test.ext"]
            test: '^\s*test\s+"([^"]+)"'
            skip: '\bskip\b'
            assertion: '\b(?:assert|expect)\w*'
            line_comment: "//"
```

| Key | What to write |
|---|---|
| `deny` | The guards to turn on. |
| `base` | The branch that Loop compares with. The default is `main`, so set this key when your branch has another name. |
| `name` | A name of your choice. `loop doctor` and the findings show it. |
| `files` | The paths of the test files, from the top of the repository. `**` matches any number of folders. |
| `test` | The start of one test. The first group in parentheses is the name of the test. |
| `skip` | The text that turns a test off. |
| `assertion` | The text of one assertion. |
| `line_comment` | The marker of a comment line. The guards do not read these lines. |
| `block_comment` | Optional. The start and the end of a comment block: `["/*", "*/"]`. |

The patterns are Java regular expressions. Put them in single quotes, so that a `\` stays as you write it. `^` is the start of a line and `$` is its end.

If your tests are in the source files, `files` must match these source files. Loop then counts every such file as a test file. So its lines do not count in `auto_merge.max_diff_lines`.

**Without this part:** the check command still runs. But Loop does not see a deleted test, a new skip or a weaker assertion. If one pattern is missing, only its guard is off: `skip` for `added_skips`, `assertion` for `weaker_assertions`. Without `test`, Loop sees only a test file that is deleted, not one test. With auto merge on and no `deny`, each result waits for your approval.

### Protect your build file

With auto merge, a change to a protected path waits for your approval. `loop init` does not know the build file of your tool. Until you add it to `extra_protected_paths`, a change to it can merge with nobody looking at it. Add it, and each file that decides which tests run:

```yaml
kinds:
  code:
    verify:
      checks:
        - { type: command, run: "zig build test" }
    delivery:
      auto_merge:
        extra_protected_paths:
          - "build.zig"
          - "build.zig.zon"
```

Keep the lines that `loop init` wrote. When your check command runs a script of the project, `loop init` already added the script.

`loop init` does not protect snapshot files, such as `*.snap`. If your tests compare with snapshots, an agent can update a snapshot together with the code. To review each such change, add `**/*.snap`.

## 5. Test the setup

1. Run `loop doctor`. The `workflow` line says if Loop can read the file.
2. Read the `guards` line of `loop doctor`. It shows how many tests your patterns find:

   ```text
   ok    guards: zig, 3 tests in 2 files
   ```

3. Compare this number with the number of tests that your tool runs. If Loop finds no test, `loop doctor` warns and names the key to check.
4. Read the last lines of `loop doctor`. They show [each part of Loop, `on` or `off`](self-hosting.md#the-parts-that-are-on-and-off).
5. Put the label `ready-for-agent` on a small issue, and run `loop run --once`.
6. Run `loop trace <issue>`. It shows the result of the check, the refused hosts and the denied paths.

## Examples

Each example has the parts of `WORKFLOW.md` that the language changes. `loop init` writes the other parts.

### Zig

This project has one package, from Codeberg. Zig keeps its tests in the source files.

Zig 0.17 cannot download from an `https` address through a proxy ([Zig issue 35294](https://codeberg.org/ziglang/zig/issues/35294)). So a script in the repository, `fetch-packages.sh`, gets the package with `curl`:

```sh
#!/bin/sh
set -e
mkdir -p .zig-cache/packages
curl -sSfL https://codeberg.org/ifreund/zig-xkbcommon/archive/v0.5.0.tar.gz | tar xz -C .zig-cache/packages
zig fetch .zig-cache/packages/zig-xkbcommon
```

`zig build --fetch` passes when the cache has all the packages, so a check with no network does not start the script. If your project has no packages, the check is only `zig build test`.

```yaml
sandbox:
  kind: seatbelt
  env:
    ZIG_GLOBAL_CACHE_DIR: ~/.zig-loop
  writable:
    - ~/.zig-loop
  read_home:
    - ~/tools/zig        # only when Zig is in your home folder
  network:
    allow:
      - codeberg.org:443 # the hosts of build.zig.zon
kinds:
  code:
    verify:
      checks:
        - { type: command, run: "zig build --fetch || sh fetch-packages.sh && zig build test" }
      guards:
        deny: [deleted_tests, added_skips, weaker_assertions]
        languages:
          - name: zig
            files: ["**/*.zig"]
            test: '^\s*test\s+("[^"]+"|\w+)\s*\{'
            skip: '\berror\.SkipZigTest\b'
            assertion: '\bexpect\w*\s*\('
            line_comment: "//"
```

### Elixir

Hex and Mix keep their files in two folders, so each one gets a variable. `--if-missing` lets the check run again with no network.

```yaml
sandbox:
  kind: seatbelt
  env:
    MIX_HOME: ~/.mix-loop
    HEX_HOME: ~/.hex-loop
  writable:
    - ~/.mix-loop
    - ~/.hex-loop
  network:
    allow:
      - repo.hex.pm:443
      - builds.hex.pm:443
kinds:
  code:
    verify:
      checks:
        - type: command
          run: "mix local.hex --force --if-missing && mix local.rebar --force --if-missing && mix deps.get && mix test"
      guards:
        deny: [deleted_tests, added_skips, weaker_assertions]
        languages:
          - name: elixir
            files: ["**/test/**/*_test.exs"]
            test: '^\s*(?:test|property)\s+"([^"]+)"'
            skip: '^\s*@(?:module|describe)?tag\s+:?skip\b'
            assertion: '\b(?:assert|refute)\w*|\bflunk\b'
            line_comment: "#"
```

The tests of Loop load this example and check its patterns. They do not run Elixir in the sandbox.

## Change the patterns of a language that Loop knows

Give your map the name of the language. Your map then replaces all the patterns of Loop for this language. So write every key, also those that you do not change.

In this example, a Python project also has assertions that start with `check_`:

```yaml
kinds:
  code:
    verify:
      checks:
        - { type: command, run: "pytest" }
      guards:
        deny: [deleted_tests, added_skips, weaker_assertions]
        languages:
          - name: python
            files: ["tests/**/*.py", "**/test_*.py"]
            test: '^\s*(?:async\s+)?def\s+(test\w*)'
            skip: '@pytest\.mark\.(?:skip|skipif|xfail)\b|\bpytest\.skip\('
            assertion: '\bassert\b|\bcheck_\w+\(|\bpytest\.raises\('
            line_comment: "#"
```

Loop always reads `kotlin` and `swift`. To replace one of them, use the same method with its name.
