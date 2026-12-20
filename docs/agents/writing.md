# Writing the docs

Loop's docs use a light form of ASD-STE100, Simplified Technical English. The goal is text that a reader understands on the first read, also when English is not their first language.

## Where the rules apply

Use these rules when you write or edit:

- `README.md`, `CONTRIBUTING.md` and `SECURITY.md`.
- `CONTEXT.md` and the ADRs in `docs/adr/`.
- The other files in `docs/`, `docs/agents/` included, except `docs/symphony/`, which is a copy of the Symphony specification.

Do not use them for CLI messages, code comments or commit messages. Keep those short.

Text that already exists changes only when you edit it for another reason. Do not rewrite a whole file only for style.

## The rules

1. Write one topic in each sentence. Use at most 20 words in an instruction and 25 words in a description.
2. Write one instruction in each sentence. Use the imperative, and put the steps in the order the reader does them.
3. Use the active voice and simple tenses. Say who does the action: Loop, the agent, or you.
4. Use one word for one meaning. Use the same term for the same thing every time, as `CONTEXT.md` defines it.
5. Use common words. Do not use idioms, and use few phrasal verbs.
6. Write paragraphs of at most 6 sentences.
7. Make each pronoun point to one clear noun. If "it" or "which" can refer to two things, write the noun again.

Loop's other writing rules also apply: sentence case for headings and titles, and no em dashes or en dashes.

## Examples

A long sentence with inserted clauses:

> **Before:** With `workspace.git: clone`, the default on a git repository and the only mode the sandbox accepts, that folder is a full clone on its own branch, `loop/<issue>`.
>
> **After:** The default mode is `workspace.git: clone`. It is also the only mode that the sandbox accepts. In this mode, the folder is a full clone on its own branch, `loop/<issue>`.

A "which" that can point to two things:

> **Before:** Tracker and pull request tokens live in Loop's own keychain file, set with `loop keychain`, which every profile denies.
>
> **After:** Loop keeps the tracker and pull request tokens in its own keychain file. You set them with `loop keychain`. No sandbox profile can read this file.

A sentence with no verb:

> **Before:** No Java for the one line installer, Homebrew or a platform release archive: the archives carry their own Java runtime.
>
> **After:** You do not need Java for the one line installer, Homebrew or a platform release archive. These archives contain their own Java runtime.
