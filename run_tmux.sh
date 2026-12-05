#!/usr/bin/env bash
# Launch a tmux session named "mods" with:
#   window 1: pi
#   window 2: lazygit
set -euo pipefail

SESSION="mods"
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$DIR"

# If the session already exists, just attach to it.
if tmux has-session -t "$SESSION" 2>/dev/null; then
    exec tmux attach-session -t "$SESSION"
fi

tmux new-session -d -s "$SESSION" -n pi -c "$DIR"
tmux send-keys -t "$SESSION:pi" 'pi' C-m

tmux new-window -t "$SESSION" -n lazygit -c "$DIR"
tmux send-keys -t "$SESSION:lazygit" 'lazygit' C-m

# Land on the first window.
tmux select-window -t "$SESSION:pi"

exec tmux attach-session -t "$SESSION"
