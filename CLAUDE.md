# Nabu

Only what the code does not say.

## Language

The maintainer writes Dutch: answer in Dutch. Code, commit messages, pull requests, issues and the documents in `docs/` are
in English.

## Way of working

- Work on a branch and open a pull request. Merge only when the maintainer says so, after every check is green.
- Ask before anything that is visible outside the repository, such as a release or removing one.
- Say what was checked and what was not.

## Checking

- `bash scripts/check.sh` before a pull request. CI uses JDK 25.
- Most native behaviour needs Linux too: on Windows, test in WSL on a copy made with `git archive`, in a directory named
  `nabu`.
- The integration tests build executables and are slow: run the ones that cover the change (`-Dit.test=...`).

## Git

- Add files by name, not `git add -A` or a whole directory: the working copy can hold files that are not to be committed
  (`docs/mac-mini-runner-proposal.md` is one).
