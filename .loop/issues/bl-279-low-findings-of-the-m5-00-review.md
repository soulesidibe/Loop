---
id: bl-279
title: "Low findings of the m5-00 review, loop resume display and old frozen rows"
state: todo
priority: 3
labels: [needs-triage]
blocked_by: []
---

## Parent

None. Backlog, not scheduled in a milestone. Low findings of round 3 of the merge risk review of pull request #111 (m5-00, acceptance commands on the GitHub tracker), Sonnet 5.5 on the whole diff and a Fable 5.2 security recheck, 2026-11-29. Rounds 1 and 2 were sent back for a high and a medium; round 3 found only lows, was approved and merged.

## What

1. `ResumeCommand.kt:207-210` and `270-272` print the commands raw. Reproduced on the `files` tracker: a command holding backspaces is drawn by a terminal as another command (`1. test -f hello.txt` over a `touch ...` entry), and `--accept-commands <digest>` then froze the hostile list. The terminal library strips `ESC[` codes but passes backspace, DEL, C1 and bidi characters, and color codes on a color terminal. Fix: in those two printers only, write every control or format character as `\uXXXX`, as `KeyValueLog.kt:134` does; the digest, the parser and what runs stay unchanged. Strongest of this list.
2. `ResumeCommand.kt:187-188` print the parked digest in messages that show no list. Reproduced: an editor swaps in a harmless body, a plain `loop resume` prints the digest and resumes, the hostile body comes back and parks on the same digest, and `--accept-commands <that digest>` accepts a list never shown. Fix: drop the digest from the messages that show no list.
3. `SqliteEventStore.adoptBareFrozenLists` (and `OpenProject.kt` near line 140) renames bare frozen rows to whatever the primary tracker is when a writer opens the store. If m5-01 switches the primary to GitHub before a writer opened the project on the new build, old `files` rows become `gh:<id>` and are dead. m5-01 has a comment to check old rows before the switch.
4. `loop resume` now needs `--accept-commands <digest>` and exits 6 on a changed list, a change of the CLI contract. Check that no script or doc calls a plain `loop resume` on such a park.

Noted, no action: a reload that adds `acceptance_commands` makes the merge check refute waiting issues with no frozen list; it fails closed. A docs line in `docs/plugins/tracker-github.md` would say so.

## Acceptance criteria

- [ ] The two `loop resume` printers escape control and format characters, with a test holding a backspace and a bidi character.
- [ ] No message of `loop resume` prints a digest without the list it belongs to, with a test.
- [ ] The m5-01 switch opened the project on the new build before the primary moved, or the old bare rows are recorded here as dropped.
- [ ] No caller of a plain `loop resume` on a changed list remains in the repository docs and scripts.
- [ ] `./gradlew build` passes.

## Comments
