# The paths of the user's home in the settings of the agents' commands: `~` or
# `~/<path>`. Nix does not need the home. The commands put the user's home in place of
# `~` when they start: `Service.readUserConfig` in agent-sandbox/scala/lib/Service.scala, and
# `profileInHome` in agent-sandbox for nono's profile. Thus the same settings work for
# each user.
{ lib }:
let
  # The path relative to `$HOME`: empty for `~`, else `/<path>`.
  underHome = path: lib.removePrefix "~" path;
in
{
  # A path in the user's home. Not `~` itself. Without the characters that a shell
  # string between double quotes changes (`inDoubleQuotes`).
  type = lib.types.strMatching "~/[^\"$`\\]+";

  # The path in a shell command, as one word.
  shellWord = path: ''"$HOME"${lib.escapeShellArg (underHome path)}'';

  # The path in a shell string between double quotes.
  inDoubleQuotes = path: "$HOME${underHome path}";

  # The path relative to the home.
  relative = path: lib.removePrefix "~/" path;

  # Whether `path` is in one of the paths `homeHidden` (relative to the home), which
  # the home mode does not show.
  isHidden = homeHidden: path: lib.any (h: lib.hasPrefix "~/${h}/" path) homeHidden;
}
