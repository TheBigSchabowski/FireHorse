#!/usr/bin/env bash
# Wrapper script to expose a remote Google Colab UCI engine (e.g. Lc0 on T4 GPU)
# as a clean local stdio engine for FireHorse and FireHorse MCP.
#
# Usage:
#   1) Set FIREHORSE_COLAB_CMD in your environment / MCP env config, e.g.:
#        export FIREHORSE_COLAB_CMD="ssh -T colab-t4 /usr/local/bin/lc0-gpu"
#      or with your Colab CLI:
#        export FIREHORSE_COLAB_CMD="colab-cli exec -- /usr/local/bin/lc0-gpu"
#   2) Or edit DEFAULT_CMD below directly and point FireHorse at this script.
#
# Keep stdout strictly reserved for UCI lines! Diagnostics go to stderr.
set -euo pipefail

DEFAULT_CMD=""
CMD="${FIREHORSE_COLAB_CMD:-$DEFAULT_CMD}"

if [ -z "$CMD" ]; then
  cat >&2 <<'EOF'
FireHorse Colab-Wrapper ist noch nicht konfiguriert.
Setze FIREHORSE_COLAB_CMD (z. B. "ssh -T colab-t4 /usr/local/bin/lc0-gpu")
oder trage deinen Colab-CLI-Befehl als DEFAULT_CMD in tools/colab/colab-uci-wrapper.sh ein.
EOF
  exit 1
fi

# shellcheck disable=SC2086
exec $CMD "$@"
