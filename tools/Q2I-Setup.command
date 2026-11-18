#!/bin/bash
# Double-click to set up Q2I on a Meta Quest 2 (macOS; on Linux run: bash Q2I-Setup.command).
# Runs q2i-setup.sh from this folder; any arguments are passed on (for example --dry-run).
HERE=$(cd "$(dirname "$0")" && pwd)
SCRIPT="$HERE/q2i-setup.sh"
[ -f "$SCRIPT" ] || SCRIPT="$HERE/tools/q2i-setup.sh"
rc=1
if [ -f "$SCRIPT" ]; then
    bash "$SCRIPT" --guided "$@"
    rc=$?
else
    echo "Could not find q2i-setup.sh next to this file."
    echo "Extract the whole Q2I zip file first (double-click it in Finder), open the"
    echo "extracted folder, then the \"tools\" folder, and double-click Q2I-Setup again."
fi
echo
read -r -p "Press Enter to close this window. " _
exit "$rc"
