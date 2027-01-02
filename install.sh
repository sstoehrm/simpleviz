#!/usr/bin/env bash
# simpleviz installer — installs the latest GitHub release into
# ~/.simpleviz (a directory this installer fully manages: reinstalls
# replace it, all but templates/) and a launcher into
# ~/.local/bin/simpleviz.
#
#   curl -fsSL https://raw.githubusercontent.com/sstoehrm/simpleviz/main/install.sh | bash
#
# Env overrides: SIMPLEVIZ_HOME (default ~/.simpleviz),
#                SIMPLEVIZ_BIN  (default ~/.local/bin)
#
# The tarball is checked against the SHA-256 digest GitHub lists for the
# release asset before anything is extracted; every download is
# HTTPS-only, redirects included.
set -euo pipefail

REPO="sstoehrm/simpleviz"
API_URL="https://api.github.com/repos/$REPO/releases/latest"
SIMPLEVIZ_HOME="${SIMPLEVIZ_HOME:-$HOME/.simpleviz}"
BIN_DIR="${SIMPLEVIZ_BIN:-$HOME/.local/bin}"
MIN_BB="1.13.226"

die() { echo "install: $*" >&2; exit 1; }

# curl, HTTPS-only (redirects too), failing on HTTP errors
fetch() { curl --proto '=https' --proto-redir '=https' -fsSL "$@"; }

check_deps() {
  local c have
  for c in curl tar; do
    command -v "$c" >/dev/null 2>&1 || die "$c is required"
  done
  command -v bb >/dev/null 2>&1 \
    || die "babashka (bb) not found — install it from https://babashka.org"
  have=$(bb --version | sed -E 's/[^0-9.]//g')
  [ "$(printf '%s\n' "$MIN_BB" "$have" | sort -V | head -n1)" = "$MIN_BB" ] \
    || die "babashka $have is too old (need >= $MIN_BB)"
}

# babashka loads nothing from a classpath entry whose path holds a %
# (#99): the install folder and the Maven cache where bb keeps the
# libraries must not have one. That cache is under Java's user.home (the
# account's home, whatever $HOME says), so ask bb for it.
check_paths() {
  local m2
  case "$SIMPLEVIZ_HOME" in *%*)
    die "$SIMPLEVIZ_HOME contains a %, and babashka can't load code from such a path — set SIMPLEVIZ_HOME to a path without one" ;;
  esac
  m2="$(bb -e '(print (System/getProperty "user.home"))')/.m2"
  case "$m2" in *%*)
    die "$m2 contains a %, and babashka can't load code from such a path — it keeps simpleviz's libraries there" ;;
  esac
}

fetch_release() { # sets TAG, TARBALL_URL and TARBALL_DIGEST
  local json fields
  json=$(fetch "$API_URL") || die "could not query $API_URL"
  # the tag, then the .tar.gz asset's URL and digest ("sha256:<hex>"),
  # one per line, empty when missing
  fields=$(bb -e '
    (let [j (cheshire.core/parse-string (slurp *in*) true)
          a (first (filter #(clojure.string/ends-with? (str (:name %)) ".tar.gz") (:assets j)))]
      (println (str (:tag_name j)))
      (println (str (:browser_download_url a)))
      (println (str (:digest a))))' <<<"$json") \
    || die "could not read the release from $API_URL"
  { IFS= read -r TAG; IFS= read -r TARBALL_URL; IFS= read -r TARBALL_DIGEST; } <<<"$fields" || true
  [ -n "$TAG" ] && [ -n "$TARBALL_URL" ] \
    || die "no .tar.gz asset found in the latest release"
}

sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | cut -d' ' -f1
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | cut -d' ' -f1
  else
    die "sha256sum or shasum is required to verify the download"
  fi
}

# fails closed: no digest, a malformed one or a mismatch stops the
# install before anything is extracted
verify_tarball() { # verify_tarball <file> <digest: sha256:<hex>>
  local want="${2:-}" have
  [[ "$want" =~ ^sha256:[0-9a-f]{64}$ ]] \
    || die "release ${TAG:-?} lists no SHA-256 digest for its tarball (got '$want') — refusing to install an unverified download"
  have=$(sha256_of "$1")
  [ "sha256:$have" = "$want" ] \
    || die "checksum mismatch for ${TARBALL_URL:-$1}: the release lists ${want#sha256:}, the download is $have — refusing to install"
}

install_files() {
  local dir
  # deliberately not `local`: the EXIT trap runs after this function's
  # scope is gone, so the variable must survive it
  tmp=$(mktemp -d)
  trap 'rm -rf "$tmp"' EXIT
  echo "downloading $TARBALL_URL"
  fetch "$TARBALL_URL" -o "$tmp/bundle.tar.gz"
  verify_tarball "$tmp/bundle.tar.gz" "${TARBALL_DIGEST:-}"
  tar xzf "$tmp/bundle.tar.gz" -C "$tmp"
  dir=$(find "$tmp" -mindepth 1 -maxdepth 1 -type d | head -n1)
  [ -n "$dir" ] || die "unexpected tarball layout (no top-level directory)"
  # the launcher below execs the release's `cli` namespace; a release
  # from before it needs the installer it shipped with
  [ -f "$dir/server/cli.clj" ] \
    || die "release $TAG predates this installer — install it with its own: curl -fsSL https://raw.githubusercontent.com/$REPO/$TAG/install.sh | bash"
  # templates/ is the user's (and their tools'): keep it, edits to a
  # shipped template included, and add only the templates it lacks.
  # It may be a symlink (to a dotfiles repo, say): copy through it.
  local templates="$SIMPLEVIZ_HOME/templates" f
  # everything else in SIMPLEVIZ_HOME goes below: refuse a folder that is
  # no install (SIMPLEVIZ_HOME=$HOME, a typo). An install has the VERSION
  # it writes; without one, it may hold only what simpleviz keeps there
  # (a bbin install, a run: templates, prefs, logs, the servers registry)
  if [ -d "$SIMPLEVIZ_HOME" ] && [ ! -f "$SIMPLEVIZ_HOME/VERSION" ] \
     && [ -n "$(find -H "$SIMPLEVIZ_HOME" -mindepth 1 -maxdepth 1 ! -name templates ! -name prefs.edn ! -name logs ! -name servers)" ]; then
    die "$SIMPLEVIZ_HOME holds files that aren't simpleviz's — set SIMPLEVIZ_HOME to an empty or new folder"
  fi
  [ ! -e "$templates" ] && [ ! -L "$templates" ] || [ -d "$templates" ] \
    || die "$templates is not a directory — move it away and rerun"
  mkdir -p "$templates"
  # its logs hold paths and doc text: yours alone
  chmod 700 "$SIMPLEVIZ_HOME"
  # prefs.edn (your page choices: theme, vi) is the user's too; servers/
  # lists the servers still running, which an update doesn't stop
  find -H "$SIMPLEVIZ_HOME" -mindepth 1 -maxdepth 1 ! -name templates ! -name prefs.edn ! -name servers -exec rm -rf {} +
  if [ -d "$dir/templates" ]; then
    for f in "$dir"/templates/*; do
      [ -e "$f" ] || continue
      if [ ! -e "$templates/${f##*/}" ] && [ ! -L "$templates/${f##*/}" ]; then
        cp "$f" "$templates"/
      fi
    done
    rm -rf "$dir/templates"
  fi
  cp -R "$dir"/. "$SIMPLEVIZ_HOME"/
  echo "$TAG" >"$SIMPLEVIZ_HOME/VERSION"
}

write_launcher() {
  mkdir -p "$BIN_DIR"
  cat >"$BIN_DIR/simpleviz" <<'LAUNCHER'
#!/usr/bin/env bash
# simpleviz launcher — generated by install.sh; reinstalling overwrites it.
# It keeps the commands that belong to this install (update, clean-all) and
# hands everything else to the babashka CLI in $SIMPLEVIZ_HOME (namespace
# `cli`), run from the caller's folder.
set -euo pipefail

SIMPLEVIZ_HOME="${SIMPLEVIZ_HOME:-$HOME/.simpleviz}"
API_URL="https://api.github.com/repos/sstoehrm/simpleviz/releases/latest"
MIN_BB="1.13.226"

die() { echo "simpleviz: $*" >&2; exit 1; }

check_bb() {
  local have
  command -v bb >/dev/null 2>&1 \
    || die "babashka (bb) not found — install it from https://babashka.org"
  have=$(bb --version | sed -E 's/[^0-9.]//g')
  [ "$(printf '%s\n' "$MIN_BB" "$have" | sort -V | head -n1)" = "$MIN_BB" ] \
    || die "babashka $have is too old (need >= $MIN_BB)"
}

# babashka loads nothing from a classpath entry whose path holds a %:
# neither this install nor the Maven cache with its libraries (under
# Java's user.home, whatever $HOME says) may have one
check_paths() {
  local m2
  case "$SIMPLEVIZ_HOME" in *%*)
    die "$SIMPLEVIZ_HOME contains a %, and babashka can't load code from such a path — reinstall with SIMPLEVIZ_HOME set to a path without one" ;;
  esac
  m2="$(bb -e '(print (System/getProperty "user.home"))')/.m2"
  case "$m2" in *%*)
    die "$m2 contains a %, and babashka can't load code from such a path — it keeps simpleviz's libraries there" ;;
  esac
}

version() { cat "$SIMPLEVIZ_HOME/VERSION" 2>/dev/null || echo "unknown"; }

# +ai: the simpleviz plugin of each agent CLI on the PATH, installed when
# it's missing, else updated to the marketplace's newest
claude_plugin() {
  echo "Claude Code: simpleviz plugin"
  if claude plugin marketplace list --json | grep -Eq '"name": *"simpleviz"'; then
    claude plugin marketplace update simpleviz || return 1
  else
    claude plugin marketplace add sstoehrm/simpleviz || return 1
  fi
  if claude plugin list --json | grep -Eq '"id": *"simpleviz@simpleviz"'; then
    claude plugin update simpleviz@simpleviz || return 1
  else
    claude plugin install simpleviz@simpleviz || return 1
  fi
  echo "Claude Code: restart it to load the new plugin"
}

codex_plugin() {
  echo "Codex: simpleviz plugin"
  if codex plugin marketplace list | grep -Eq '^simpleviz[[:space:]]'; then
    codex plugin marketplace upgrade simpleviz || return 1
  else
    codex plugin marketplace add sstoehrm/simpleviz || return 1
  fi
  # add installs it, and reinstalls it clean when it's there
  codex plugin add simpleviz@simpleviz || return 1
}

grok_plugin() {
  echo "Grok: simpleviz plugin"
  # older groks print "  simpleviz: <url>", newer ones "simpleviz  local  <url>"
  if grok plugin marketplace list | grep -Eq '^ *simpleviz(:|[[:space:]])'; then
    grok plugin marketplace update simpleviz || return 1
  else
    grok plugin marketplace add sstoehrm/simpleviz || return 1
  fi
  # installed as simpleviz-<hash>: simpleviz [...] (simpleviz)
  if grok plugin list | grep -Eq ': simpleviz \[.*\(simpleviz\)$'; then
    grok plugin update simpleviz || return 1
  else
    grok plugin install simpleviz@simpleviz --trust || return 1
  fi
}

# no marketplace step: agy installs from the repository's folder, and
# installing again replaces the copy that's there
agy_plugin() {
  echo "Antigravity: simpleviz plugin"
  agy plugin install https://github.com/sstoehrm/simpleviz/tree/main/plugins/simpleviz || return 1
}

ai_plugins() {
  local found=0 failed=0
  if command -v claude >/dev/null 2>&1; then
    found=1
    claude_plugin || { failed=1; echo "simpleviz: the Claude Code plugin failed — see above" >&2; }
  fi
  if command -v codex >/dev/null 2>&1; then
    found=1
    codex_plugin || { failed=1; echo "simpleviz: the Codex plugin failed — see above" >&2; }
  fi
  if command -v grok >/dev/null 2>&1; then
    found=1
    grok_plugin || { failed=1; echo "simpleviz: the Grok plugin failed — see above" >&2; }
  fi
  if command -v agy >/dev/null 2>&1; then
    found=1
    agy_plugin || { failed=1; echo "simpleviz: the Antigravity plugin failed — see above" >&2; }
  fi
  [ "$found" -eq 1 ] || die "+ai: none of claude, codex, grok and agy is on the PATH"
  [ "$failed" -eq 0 ] || exit 1
}

update() {
  local latest installer ai=0 arg
  for arg in "$@"; do
    case "$arg" in
      +ai) ai=1 ;;
      *) die "update takes only +ai (the Claude Code, Codex, Grok and Antigravity plugins too), not: $arg" ;;
    esac
  done
  latest=$(curl --proto '=https' --proto-redir '=https' -fsSL "$API_URL" | grep -m1 '"tag_name"' \
           | sed -E 's/.*: *"([^"]+)".*/\1/') \
    || die "could not query the latest release"
  [ -n "$latest" ] || die "could not read the latest release tag"
  if [ "$latest" = "$(version)" ]; then
    echo "simpleviz $(version) is already up to date"
  else
    echo "updating $(version) -> $latest"
    # run the new release's installer, never a stored copy: an installer
    # writes the launcher embedded in itself, so an old one would keep
    # reinstalling its old launcher next to the new files. It comes over
    # HTTPS only, from the release's tag, and checks the release tarball's
    # SHA-256 before it installs anything
    installer=$(mktemp)
    curl --proto '=https' --proto-redir '=https' -fsSL \
      "https://raw.githubusercontent.com/sstoehrm/simpleviz/$latest/install.sh" \
      -o "$installer" || { rm -f "$installer"; die "could not download the $latest installer"; }
    SIMPLEVIZ_HOME="$SIMPLEVIZ_HOME" bash "$installer"
    rm -f "$installer"
  fi
  if [ "$ai" -eq 1 ]; then ai_plugins; fi
}

clean_all() {
  local procs line pid found=0
  command -v pgrep >/dev/null 2>&1 || die "clean-all needs pgrep"
  # every CLI process of this install runs with exactly this --config;
  # only serve and demo keep running
  procs=$(pgrep -af -- "--config $SIMPLEVIZ_HOME/bb.edn -m cli" || true)
  while IFS= read -r line; do
    [ -n "$line" ] || continue
    pid=${line%% *}
    found=1
    echo "killing ${line#* }"
    kill "$pid" 2>/dev/null || true
  done <<<"$procs"
  [ "$found" -eq 1 ] || echo "simpleviz: no running servers"
}

# each branch exits: the installer rewrites this file while it runs, and
# bash must not read on into the new one
case "${1:-}" in
  update) shift; update "$@"; exit ;;
  clean-all) clean_all; exit ;;
  *)
    check_bb
    check_paths
    [ -d "$SIMPLEVIZ_HOME" ] || die "$SIMPLEVIZ_HOME not found — run install.sh first"
    exec bb --config "$SIMPLEVIZ_HOME/bb.edn" -m cli "$@"
    ;;
esac
LAUNCHER
  chmod +x "$BIN_DIR/simpleviz"
}

main() {
  check_deps
  check_paths
  fetch_release
  install_files
  write_launcher
  case ":$PATH:" in
    *":$BIN_DIR:"*) ;;
    *) echo "note: $BIN_DIR is not on your PATH — add it to use 'simpleviz'" ;;
  esac
  echo "installed simpleviz $TAG"
  echo "  files:    $SIMPLEVIZ_HOME"
  echo "  launcher: $BIN_DIR/simpleviz"
  echo "try: simpleviz demo"
}

if [ "${SIMPLEVIZ_INSTALL_SOURCED:-}" != "1" ]; then
  main "$@"
fi
