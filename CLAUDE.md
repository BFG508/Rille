# Instructions for assistants

## Language

- Code, comments, file names, documentation and commits are in English.
- Everything the user of the app sees is in Spanish, in `app/src/main/res/values/strings.xml`.

## Anti-slop skills

They are Git submodules in `vendor/skills`. Read the one that applies before you start:

| When | Skill |
|---|---|
| Writing or editing prose: README, changelog, release notes, on-screen text | `vendor/skills/cursor-plugins/pstack/skills/unslop/SKILL.md` |
| Reviewing the app's screens or how they behave | `vendor/skills/unslop-anything/skills/unslop-anything/SKILL.md` |
| Designing or reworking the interface | `vendor/skills/unslop-ui/skills/unslop/SKILL.md` |

Rille has its own brand, and it wins over any default in a skill: the logo in `brand/logo.svg`, and the colours, typeface and rules in `app/src/main/kotlin/app/rille/dj/ui/Theme.kt`. Colour means a deck or a state. It never decorates.

If the folders are empty, run `git submodule update --init --depth 1`. The pinned commits only move on purpose: read what changed in a skill before you commit a newer one, because assistants follow it.

## Repository

- Work goes straight to `main`. Only the owner creates branches.
- Secrets live in `secrets/`, which Git ignores. Never open, print or publish them.
- Tests live in `tests/`: `unit`, `device` and `engine`.
- `VERSION` holds the version number. `CHANGELOG.md` gets an entry for every release.
