#!/usr/bin/env bash
# Install Verified Handoff: checkpoint CLI + assistant skill. No sudo.
# One-liner:
#   curl -fsSL https://raw.githubusercontent.com/rahulJava/verified-handoff/main/install.sh | bash
# Safer: clone the repo, read this script, then run ./install.sh
set -euo pipefail

REPO_URL="${VERIFIED_HANDOFF_REPO:-https://github.com/rahulJava/verified-handoff.git}"
PREFIX="${VERIFIED_HANDOFF_PREFIX:-$HOME/.local}"
DATA_HOME="${XDG_DATA_HOME:-$HOME/.local/share}"
INSTALL_DIR="${VERIFIED_HANDOFF_HOME:-$DATA_HOME/verified-handoff}"
PROJECT=""

usage() {
  cat <<'EOF'
Usage: install.sh [--project DIR] [--prefix DIR] [--install-dir DIR]

Installs:
  checkpoint wrapper -> <prefix>/bin/checkpoint   (default ~/.local/bin)
  source + skill     -> ~/.local/share/verified-handoff (or XDG_DATA_HOME)

Options:
  --project DIR     Also copy skills/verified-handoff/SKILL.md into DIR and
                    append the AGENTS.md instruction if not already present.
  --prefix DIR      Wrapper prefix (default ~/.local).
  --install-dir DIR Clone/build directory.
  -h, --help        Show this help.
EOF
}
while [ $# -gt 0 ]; do
  case "$1" in
    --project) PROJECT="${2:?--project needs a directory}"; shift 2;;
    --prefix) PREFIX="${2:?--prefix needs a directory}"; shift 2;;
    --install-dir) INSTALL_DIR="${2:?--install-dir needs a directory}"; shift 2;;
    -h|--help) usage; exit 0;;
    *) echo "unknown option: $1" >&2; usage >&2; exit 2;;
  esac
done

command -v git >/dev/null 2>&1 || { echo "error: git is required" >&2; exit 1; }
command -v java >/dev/null 2>&1 || { echo "error: Java 21+ is required" >&2; exit 1; }
command -v javac >/dev/null 2>&1 || { echo "error: javac (JDK 21+) is required, not only a JRE" >&2; exit 1; }
JAVA_MAJOR="$(java -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -1)"
if [ -z "$JAVA_MAJOR" ] || [ "$JAVA_MAJOR" -lt 21 ]; then
  echo "error: Java 21+ required; found: $(java -version 2>&1 | head -1)" >&2; exit 1
fi

# If run from a local clone, install from it; otherwise clone/update.
SCRIPT_DIR=""
if [ -n "${BASH_SOURCE[0]:-}" ] && [ -f "${BASH_SOURCE[0]}" ]; then
  SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
fi
if [ -n "$SCRIPT_DIR" ] && [ -f "$SCRIPT_DIR/build.sh" ] && [ -d "$SCRIPT_DIR/src/main/java/handoff" ]; then
  if [ "$SCRIPT_DIR" != "$INSTALL_DIR" ]; then
    mkdir -p "$INSTALL_DIR"
    # Copy source without build outputs or .git.
    (cd "$SCRIPT_DIR" && tar cf - --exclude=.git --exclude=out --exclude=out-test --exclude=target .) \
      | (cd "$INSTALL_DIR" && tar xf -)
  fi
else
  if [ -d "$INSTALL_DIR/.git" ]; then
    git -C "$INSTALL_DIR" pull --ff-only
  else
    mkdir -p "$(dirname "$INSTALL_DIR")"
    git clone --depth 1 "$REPO_URL" "$INSTALL_DIR"
  fi
fi

(cd "$INSTALL_DIR" && ./build.sh)
mkdir -p "$PREFIX/bin"
cat > "$PREFIX/bin/checkpoint" <<EOF
#!/usr/bin/env bash
exec java -Dsun.jnu.encoding=UTF-8 -Dfile.encoding=UTF-8 -cp "$INSTALL_DIR/out" handoff.CheckpointCli "\$@"
EOF
chmod +x "$PREFIX/bin/checkpoint"

if [ -n "$PROJECT" ]; then
  mkdir -p "$PROJECT/skills/verified-handoff"
  cp "$INSTALL_DIR/skills/verified-handoff/SKILL.md" "$PROJECT/skills/verified-handoff/SKILL.md"
  AGENTS="$PROJECT/AGENTS.md"
  touch "$AGENTS"
  if ! grep -q "skills/verified-handoff/SKILL.md" "$AGENTS"; then
    cat >> "$AGENTS" <<'EOF'

Before resuming work from another AI session, follow skills/verified-handoff/SKILL.md.
Run checkpoint discovery first. Do not edit code until verification returns MATCH,
or the developer explicitly chooses how to handle REVIEW_REQUIRED or drift.
EOF
  fi
  echo "skill installed into project: $PROJECT/skills/verified-handoff/SKILL.md"
fi

"$PREFIX/bin/checkpoint" --help >/dev/null 2>&1 || true
echo "installed: $PREFIX/bin/checkpoint"
echo "source+skill: $INSTALL_DIR"
case ":$PATH:" in
  *":$PREFIX/bin:"*) echo "try: checkpoint discover --repo ." ;;
  *) echo "add to PATH: export PATH=\"$PREFIX/bin:\$PATH\"" ;;
esac
