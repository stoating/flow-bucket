# flow-bucket
reusable GitHub workflows built from bucketed functions
([fun-bucket](https://github.com/stoating/fun-bucket))

A flow is a reusable workflow whose steps are stages. Your repository keeps
only a config, and calls the flow from its own events and by hand:

```clojure
;; .github/flow/checks.edn
{:checks [{:id :jvm  :name "Tests on the JVM" :run ["clojure" "-M:test"]}
          {:id :lint :name "Lint"             :run ["clj-kondo" "--lint" "src" "test"]}]
 :runs-on "ubuntu-24.04"}
```

```yaml
# .github/workflows/test.yml
on:
  push:
  pull_request:
  workflow_dispatch:
    inputs:
      overrides:
        description: EDN over the config, e.g. {:only [:jvm]}
        type: string
        default: ""
jobs:
  checks:
    permissions:
      contents: read
      id-token: write   # flow-bucket's start job reads which commit of it runs
    uses: stoating/flow-bucket/.github/workflows/checks.yml@<tag or commit>
    with:
      config: .github/flow/checks.edn
      overrides: ${{ inputs.overrides || '' }}
```

## The context

A flow's starting context is three layers, each deep-merged over the one
before (maps key by key; any other value replaces):

1. the flow's defaults, in flow-bucket's `config/`: `_core.edn` for every
   flow (`:runs-on`, `:timeout-minutes`, `:tools`), then the flow's
   own (`checks.edn`, `mirror.edn`, `release.edn`);
2. your repository's config;
3. a manual run's `overrides` (on an event there are none).

So anything in the defaults can be changed in your config, and anything at
all for one run by hand. A flow has two jobs: `start` builds the context (it
runs on `ubuntu-latest`), and the main job takes its runner, time limit and
tool versions from it, then runs the rest of the stages.

Each stage prints its logs and what it added to the context, then hands the
context on to the next stage (`target/flow/context.edn` here; on GitHub
`.flow/run/context.edn`, beside flow-bucket's checkout, since the project's
own build may clean `target/`, as a deploy's jar build does; the final one is the
run's `flow-context` artifact; between jobs, the stage action's `context-edn`
output). A later YAML step reads it from the stage action's `context` output:
`fromJSON(steps.<id>.outputs.context).target`.

## The flows

- `checks.yml` runs `start`, `checks/01-run` (every check, or those in
  `:only`; even after one failed) and `checks/02-report` (a table in the run's
  summary; fails when a check failed).
- `mirror.yml` makes another repository a copy of parts of yours, and
  commits and pushes when that changed it: its config names the `:target`
  repository and what to `:copy` there (the commit `:message`, `:committer`
  and checkout `:dir` have defaults); the caller passes a deploy key for the
  target as the `deploy-key` secret.
- `release.yml` releases a Clojure library, run by hand with a version, in
  two jobs. `check`, with a read-only token and no secrets: `release/01-prepare`
  (the branch, no local changes, the tag new here and on origin, the notes
  file there; no file in them a link), `release/02-bump` (the version set in
  each of the config's `:version-files`, `{:path :before :after}`),
  `release/03-run-checks` and `release/04-report-checks` (as the checks flow
  runs them; those of `.github/flow/checks.edn` by default). Then `publish`, in a GitHub environment (`release` by default)
  that holds the Clojars user and token (the caller passes them as the
  `clojars-username` and `clojars-token` secrets: a called workflow gets
  only the secrets passed to it) and requires an approval: from a fresh checkout and no dependency cache, `release/01-prepare`
  and `release/02-bump` again, `release/05-commit` (commit and tag, here), a plain
  step that deploys (`clojure -T:build deploy` by default, the only step
  with the token), `release/06-push` (the branch and the tag), a plain step that
  publishes the GitHub release from the notes (`release-notes/<version>.md`
  by default), its `:title`, with the `:assets` attached (e.g. the jar), and,
  when `:cljdoc` names the library, a request for cljdoc to build its docs.
  So the library's tests, and every dependency they load, never run where
  the token is. A failed deploy leaves nothing pushed: run it again. A run
  that failed after its deploy can be run again too: with `:library`
  (`"group/artifact"`), `release/01-prepare` asks Clojars whether the
  version is there already, and then the jar is only built (the `build`
  input), not deployed, since Clojars never takes a version twice. The
  caller grants `contents: write` and `id-token: write`, and pins flow-bucket
  (the `@ref` in `uses`) to a tag or commit; flow-bucket's deps.edn pins the
  bucket and fun-bucket it runs with.
- `nixos-deploy.yml` deploys a NixOS host's configuration with deploy-rs
  (magic rollback), in two jobs you approve one after the other: `check`
  pins the node's host key (from the config's `:host-keys`), checks the
  flake, builds the node's system and shows what deploying it would change
  (`--dry-activate`); `deploy` builds it again, deploys it, and checks the
  node runs it, healthy, with its `:sites` answering. Here, `bb flow-run
  nixos-deploy <config> fra1-01` runs 01–03 and pauses before the deploy.
  With `:rollback true` (or a generation's number; the workflow's `rollback`
  input), the same stages switch the host back to a system it ran before:
  stage 2 finds that generation on the host, 3 dry-activates it, 4 switches
  to it; nothing is built.
- `app-deploy.yml` releases one app onto a host, in two jobs: `build` runs
  the config's `:build` (tests and the build, as checks) and uploads the
  `:artifact` (a `:file`, or a `:folder`); `release`, after your approval,
  logs in as `:release-user` (pinned to `:host-key`), sends the artifact to
  its own folder, `:releases/<sha>/`, points `:current-link` at it and
  `:previous-link` at the one it replaced (each a symlink renamed over the
  old), restarts `:service` when there is one, and waits for `:health` to
  answer 2xx (and contain `:health-contains`). When it doesn't, the old
  release is made current again and the job fails. Old releases go last (the
  newest `:keep-releases` stay, and the two linked always). With `:rollback
  true` (the workflow's `rollback: previous`), nothing is built: the two
  links swap. What serves `current` (a service, a web server) is the host's
  own configuration. One config per app (e.g.
  `.github/flow/<app>/app-deploy.edn`; defaults in `config/app-deploy.edn`).
  Here, `bb flow-run app-deploy <config>` runs 01–03 and pauses before the
  release.
- `dns.yml` makes a domain's DNS records (DigitalOcean's) what the config
  says, in two jobs you approve one after the other: `plan` reads the
  records and shows, for each record in `:records`, whether it is created,
  updated, deleted (`:absent true`) or left; `apply` works that out again,
  applies it and reads the records back. Only the records named are touched.
  Two records of a type and name where the config names one stop the plan.
  One config per domain (e.g. `.github/flow/dns/<domain>.edn`; defaults in
  `config/dns.edn`). Here, `bb flow-run dns <config>` runs the plan and
  pauses before applying.
- `nixos-provision` (no workflow yet: it runs here) turns a host name into a
  NixOS droplet running the flake's configuration, which `fb nix deploy`
  manages from then on. Run it from the nixos flake with a config such as
  `.github/flow/nixos-provision/fra1-02.edn` (`{:host "fra1-02" :ssh-key
  "<DO key name>" :identity "~/.ssh/id_ed25519_protected" :domain
  "example.com" :region "fra1" :fallback-regions ["ams3"]}`; defaults in
  `config/nixos-provision.edn`) and the token in `DIGITALOCEAN_TOKEN`.
  `01-plan` checks the config, the token and the SSH key, that the host is
  new, and picks the region: `:region`, or the first of `:fallback-regions`
  when it doesn't offer the sizes; `02-droplet` creates it at
  `:size` (default `s-1vcpu-1gb`, whose 25 GB disk it keeps for good) (or adopts it
  with `:adopt true`) and reads its address; `03-host-key` makes the host key
  in a private temporary folder and its age recipient; `04-host-config`
  writes the host into `:hosts-file` (JSON, its keys named by
  `:host-fields`) and, when `:secrets-file` is given, checks
  `:sops-config` names the host and re-encrypts it; it stages them (you
  commit); `05-check`
  checks the flake, builds the host's system and shows the change. The run
  pauses there: nothing is erased yet. `bb flow-run nixos-provision --from
  nixos-provision/06-dns` goes on: the A record, the install (the droplet
  grown to `:install-size`, `s-1vcpu-2gb`, CPU and RAM only, as the installer
  needs 2 GB of RAM; then nixos-anywhere), a check pinned to the new host
  key, the resize back to `:size`, and deleting the private folder. A failed run deletes
  nothing: the droplet stays (it says what it costs), and a run `--from` the
  failed stage goes on (`--from nixos-provision/07-install disko install
  reboot` for an install that failed after kexec).

Each flow's jobs are a short list of flow-bucket's actions. The shared ones
are in `.github/actions/_core/`: `start` (the start job: set up, make the
context), `resume` (a main job's first step: the context's tools, the
context), `stage` (one stage), `setup` and `upload-context`. A flow's own are
in its folder (`checks/01-run`; `mirror/01-prepare`, `mirror/02-publish`;
`release/01-check`, `release/02-commit`, `release/03-publish`), each a few stages in
order; a new flow gets a folder of its own and reuses `_core/`. Only steps
that hold a secret stay in the workflow itself.

A flow's code reads like a script. Each stage is a file
(`src/flow_bucket/release/01_prepare.clj`): a few plain functions, its
steps, each calling [fun-bucket](https://github.com/stoating/fun-bucket)
and printing what it did, then `main`, which threads the context through
them:

```clojure
(defn main
  [ctx version]
  (-> ctx
      (assoc :version version)
      check-the-version
      check-the-config
      fill-in-the-version
      look-at-the-repository
      take-the-checks))
```

A step that finds a problem throws, saying why, and the stage stops there.

When a stage fails, the run's summary says how to run it again here:
download the run's flow-context artifact (the context file: a failed stage
hands on the context it was given, so it holds what the stage started
from), then, from your repository at that commit, `bb --config
../flow-bucket/bb.edn flow <stage> [args] --context
target/flow-debug/context.edn`. Its last `:flow :stages` entry names the
stage, its arguments and why it failed.

A whole flow runs here too, from the repository it checks (or releases, or
mirrors), with flow-bucket next to it: start, then each stage in the order
its files are numbered, each on the context the one before wrote, printing
as it goes, as the workflow does. It stops before a stage that publishes
(`mirror/04-push`, `release/06-push`): the workflow runs those, after the
deploy that holds the token. It pauses before a stage marked to pause
(`nixos-provision/06-dns`, which begins erasing), and `--from <stage>` goes
on from there, on the context the run left.

```bash
bb --config ../flow-bucket/bb.edn flow-run checks .github/flow/checks.edn             # [jvm lint]: the first stage's args
bb --config ../flow-bucket/bb.edn flow-run release .github/flow/release.edn 0.2.0     # bumps, checks, commits and tags here
bb --config ../flow-bucket/bb.edn flow-run release .github/flow/release.edn 0.2.0 --until release/04-report-checks
bb --config ../flow-bucket/bb.edn flow-run nixos-provision .github/flow/nixos-provision/fra1-02.edn   # 01-05, then pauses
bb --config ../flow-bucket/bb.edn flow-run nixos-provision --from nixos-provision/06-dns              # 06-10
```

or from a REPL: `(flow/run "checks" ".github/flow/checks.edn")` with
`flow` being `flow-bucket.-core.flow` (options `:args`, `:until`, `:from`,
`:overrides`). The mirror flow needs the target
cloned in its `:dir` (`.flow/target`) first: the workflow does that with
the deploy key.

How much it prints is the config's `:logging`: `:standard` (the default: what
each step tries, found and does), `:traced` (also a `-->` / `<--` line
for each step and fun-bucket function it calls, nested) or `:full` (debug:
those with each call's args and returns, cut short). Set
it in the flow's config, or for one run with `--overrides '{:logging
:full}'`.

A run prints each stage as it goes: `=== <stage>`, then `-- <step>` for
each step, with the log lines of what it called (the git commands, the
versions set, each check's result), what the stage set in the context, and
`=== <stage>: done in 1.2s` or `FAILED` with why. `target/flow/context.edn`
holds the context after the last stage.

One stage at a time:

```bash
bb --config ../flow-bucket/bb.edn flow start checks .github/flow/checks.edn   # [--overrides '{:only [:jvm]}']
bb --config ../flow-bucket/bb.edn flow checks/01-run      # or: checks/01-run jvm lint
bb --config ../flow-bucket/bb.edn flow checks/02-report
```

## Developing flow-bucket

Work in the [devenv](https://devenv.sh) shell (`devenv shell`, or direnv):
it provides every tool at the version in `devenv.lock`, on Linux, macOS and
Windows through WSL.

```bash
clojure -M:test              # the test suite
clojure -M:nrepl             # an nREPL with CIDER middleware
bb test:lib                  # the test suite again, under babashka
bb test:bb                   # the tests of the babashka scripts in bb/
```

Coding agents can evaluate code in that REPL through
[clojure-mcp](https://github.com/bhauman/clojure-mcp). Choose the ones you
use in your own `devenv.local.nix` (not committed), copied from
`devenv.local.nix.example`:

```bash
cp devenv.local.nix.example devenv.local.nix   # then edit: agents = [ "claude" "codex" ];
```

On entering the shell, devenv installs those agents and runs
`agent-config` for them, which writes each one's clojure-mcp config
(`.mcp.json`, `.codex/config.toml`, `.gemini/settings.json`; none is
committed).

Contributors, human or agent, should read [AGENTS.md](AGENTS.md).
