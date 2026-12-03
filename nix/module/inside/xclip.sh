# In the sandbox, Linux: the agent's xclip (`clipboardImages` in sandbox.nix). Some
# agents (such as agy) use xclip when WAYLAND_DISPLAY is unset. It knows only the
# two commands that read an image from the clipboard: `xclip -selection clipboard -t
# TARGETS -o` and `xclip -selection clipboard -t image/<type> -o`. It sends the
# request to agent-clipboard-images outside the sandbox (clipboard-request.sh), and
# does not check the type. clipboard-images-linux.sh gives only images. The agent can
# write to the socket without this script, thus the filter must be outside the
# sandbox.

selection=""
target=""
out=0
while [ "$#" -gt 0 ]; do
  case "$1" in
    -selection | -sel)
      [ "$#" -ge 2 ] || break
      selection=$2
      shift 2
      ;;
    -t | -target)
      [ "$#" -ge 2 ] || break
      target=$2
      shift 2
      ;;
    -o | -out)
      out=1
      shift
      ;;
    *)
      break
      ;;
  esac
done

if [ "$#" -ne 0 ] || [ "$out" -ne 1 ] || [ -z "$target" ] || { [ "$selection" != "clipboard" ] && [ "$selection" != "c" ]; }; then
  echo "xclip: in the sandbox, only 'xclip -selection clipboard -t TARGETS -o' and 'xclip -selection clipboard -t image/<type> -o' work. They give only images." >&2
  exit 1
fi

if [ "$target" = "TARGETS" ]; then
  request=list
else
  request=$target
fi

clipboard_print "$request" xclip
