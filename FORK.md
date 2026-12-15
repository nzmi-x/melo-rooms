# Personal fork rules (naz)

This fork is **personal**. Its features are not going upstream. Upstream Melo
(`aarush-io/melo`) is a base-version supplier: we rebase onto its tags and keep
our additions on top. Do not open PRs with these features, do not hardcode
personal endpoints/tokens into anything meant for upstream, and do not publish
builds beyond naz's friends.

## Branches

- `main` — the personal fork. Currently based on upstream `v1.5.0` (`a500910`).
- `archive/rooms-stack` — the pre-1.5 parallel rooms stack (`defd0ed`), kept
  read-only for reference. Do not build on it.
- `feat/room-app-mute`, `perf/playlist-no-live-blur` — old slices, already
  absorbed into `main` in reworked form. Reference only.

## Personal features (keep the diff small and separable)

App: self-hosted origin addon preset + self-heal, warm/prefetch client,
lossless download policy + no-addon notice, "Mute this phone" in Together,
playlist scroll perf (no live backdrop recording), permanent rooms + friends
roster + admission policy in the Together UI, Discord bot controls in the
Together room screen.

Server (lite, ours): upstream Go Together backend with permanent rooms /
policy / knock / friends / `botcmd` relay (`backend/` in this repo, unit
`melo-together`, `together.tinymong.dev`); origin service and Naz Music bot
live in the separate `listen-together` repo.

Rules that keep rebases cheap:

- One personal feature per commit; new files over edits to upstream files.
- Upstream files keep their structure; personal code hooks in minimally.
- Secrets/URLs (`TOGETHER_SERVER`, `BOT_CONTROL_URL`, `BOT_CONTROL_TOKEN`)
  come from `local.properties` only — never committed.
- Never weaken or delete an upstream test to get green.

## Rebase routine (per upstream release)

1. Fetch the new tag from `upstream` remote; branch from it.
2. Re-apply personal commits in order; resolve conflicts by keeping upstream
   structure and re-applying our intent.
3. Gates, one heavy command at a time:
   `sh ./gradlew --no-daemon --max-workers=2 :app:testPhoneDebugUnitTest`
   then `:app:assemblePhoneDebug -PmeloTestApplicationId=in.melo.rooms`.
   Backend: `go test ./...` in `backend/`.
4. Deploy server binary to lite only if `backend/` changed; verify healthz.
5. Phone smoke test before calling it done: bot start/stop, mute-this-phone,
   playlist scroll, permanent room join after server restart.
6. Tag `personal-<version>.<n>` on the result. Copy the APK next to the repo
   as `melo-<version>-personal<n>.apk` with its sha256 reported.

## Known accepted weaknesses (personal server, friends only)

- Identity is self-asserted `userId` (upstream model): a determined friend
  could impersonate another install or grab an accepted knock token by
  polling. Accepted for now; revisit only if the APK spreads beyond friends.
- Bot control token and origin token ride inside the APK. Treat anyone with
  the APK as trusted.
