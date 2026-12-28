# The macOS runner

A Mac mini (Apple Silicon) of the project runs the macOS jobs that GitHub's hosted runners often have no machine for.

## Which jobs use it

The repository variable `MACOS_RUNNER` decides (*Settings, Secrets and variables, Actions, Variables*):

- not set: everything runs on `macos-latest`, as before;
- `["self-hosted","macOS","ARM64"]`: releases, the verification of a release, and macOS jobs that are started by hand or on a schedule run on
  the Mac mini.

**A job of a pull request never runs on it.** The repository is public, and a self-hosted runner runs whatever a workflow tells it. Keep
*Settings, Actions, General, Fork pull request workflows* on "Require approval for all external contributors", and look at every change of
`.github/workflows/` before approving: a fork can change `runs-on`.

When the machine is off, delete the variable; no commit is needed.

## How it is set up

As an administrator:

1. FileVault and the firewall on, automatic login off.
2. A standard (not administrator) user `ci`, with *Remote Login* for that user only.
3. Xcode command line tools, Homebrew, and `brew install bdw-gc pkg-config coreutils maven gh`. `ci` cannot install with Homebrew: the workflows only
   install what is missing, so a new dependency of a macOS job has to be installed here.
4. `sudo mkdir -p /Users/runner && sudo chown ci /Users/runner`: `actions/setup-python` installs only there.
5. `sudo pmset -a sleep 0 disksleep 0 autorestart 1`. After a restart FileVault has to be unlocked by hand.

As `ci`:

6. Unpack the [runner](https://github.com/actions/runner/releases) for `osx-arm64` in `~/actions-runner` and compare its checksum.
7. `./config.sh --url https://github.com/potjerodekool/nabu --name macmini --labels self-hosted,macOS,ARM64`, with the token of
   *Settings, Actions, Runners, New self-hosted runner*.
8. Put `/opt/homebrew/bin` first in `~/actions-runner/.path`, and copy `bin/runsvc.sh` to `~/actions-runner/runsvc.sh`.

As an administrator again, so that it starts without a login:

9. `/Library/LaunchDaemons/nabu.actions-runner.plist` (owner `root:wheel`) with `UserName` `ci`, `WorkingDirectory`
   `/Users/ci/actions-runner`, `ProgramArguments` `/Users/ci/actions-runner/runsvc.sh`, `HOME` `/Users/ci`, `RunAtLoad` and `KeepAlive`; then
   `sudo launchctl bootstrap system /Library/LaunchDaemons/nabu.actions-runner.plist`.

## Limits

- One job at a time; a second one waits.
- The machine is not clean between jobs: the home directory of `ci` (the Maven cache, `~/.nabu`) stays.
- No `sudo`: the core dumps of `native-macos.yml` need a hosted runner.
