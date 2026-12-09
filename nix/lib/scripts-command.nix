# A command that runs a subcommand of a program of packages/scala-native.nix (for
# example, `agent-sandbox`) with its settings: a wrapper that runs `<program>
# <subcommand> --config <file>`, where Nix wrote the settings (JSON) into the file. It
# sets SCRIPTS_COMMAND to its own path (`Proc.execSelfWithSudo`). nix/module/ makes
# the agents' commands with it. `passArgs = true` puts `--`
# before the command's arguments, so the subcommand gets them all as they are (also
# the ones that start with `-`) and gives them to the program that it runs.
#
# With `completions` (by default, when not `passArgs`), the command also has a bash and
# a zsh completion: they ask the program (`<program> --complete <subcommand> [--config
# <file>] <words...>`, agent-sandbox/scala/lib/Completion.scala) what the word under the
# cursor can be: an option, a subcommand or a value of an argument. The values can come
# from the settings (the modes of agent-mode). Where the program offers nothing (a
# free-form argument), the shell completes file names. A command that no person types
# (a receiver of a socket, a command only in the sandbox's PATH) sets `completions =
# false`.
#
# The wrapper, the settings and the completions are in one derivation: a module makes
# many commands, and each derivation more makes the build slower.
{
  pkgs,
  lib,
  package,
}:

{
  name,
  subcommand ? name,
  settings ? null,
  runtimeInputs ? [ ],
  passArgs ? false,
  completions ? !passArgs,
}@args:
let
  inherit (import ./checks.nix { inherit lib; }) check checkArgs;
  # The name is also in the name of the completion's bash function.
  word = check.matching "a word of letters, digits, - and _" "[A-Za-z0-9_-]+";

  out = placeholder "out";
  bin = "bin/${name}";
  configFile = "share/scripts-command/${name}.json";
  bashCompletion = "share/bash-completion/completions/${name}";
  zshCompletion = "share/zsh/site-functions/_${name}";

  # `--config <file> `, or nothing without settings.
  config = lib.optionalString (settings != null) "--config ${out}/${configFile} ";

  # The same start as `writeShellApplication`, without its shellcheck: the text is
  # always the same, and shellcheck for each command makes the build slow.
  wrapper = ''
    #!${pkgs.runtimeShell}
    set -euo pipefail
    ${lib.optionalString (
      runtimeInputs != [ ]
    ) ''export PATH="${lib.makeBinPath runtimeInputs}:$PATH"''}
    export SCRIPTS_COMMAND="$0"
    exec ${lib.getExe package} ${subcommand} ${config}${lib.optionalString passArgs "-- "}"$@"
  '';

  # The files of the command other than the wrapper: their paths in `$out` and their
  # text.
  files =
    lib.optionalAttrs (settings != null) {
      ${configFile} = builtins.toJSON settings;
    }
    // lib.optionalAttrs completions {
      # bash-completion loads it when the user first presses Tab after `name`.
      ${bashCompletion} = ''
        _scripts_complete_${name}() {
          local IFS=$'\n'
          COMPREPLY=($(${lib.getExe package} --complete ${subcommand} ${config}"''${COMP_WORDS[@]:1:COMP_CWORD}" 2>/dev/null))
        }
        complete -o default -F _scripts_complete_${name} ${name}
      '';

      # zsh's compinit finds it in the profile's share/zsh/site-functions. One candidate
      # per line.
      ${zshCompletion} = ''
        #compdef ${name}
        local -a candidates
        candidates=(''${(f)"$(${lib.getExe package} --complete ${subcommand} ${config}"''${(@)words[2,CURRENT]}" 2>/dev/null)"})

        if (( ''${#candidates} )); then
          compadd -a candidates
        else
          _files
        fi
      '';
    };

  # The name of the environment variable that holds the text of a file (`passAsFile`).
  varOf = path: "file_" + lib.replaceStrings [ "/" "." "-" ] [ "_" "_" "_" ] path;

  fileVars = lib.mapAttrs' (path: text: lib.nameValuePair (varOf path) text) files;

  # Copies each file from its `passAsFile` file into `$out`.
  copyFiles = lib.concatMapStrings (path: ''
    install -D -m 444 "''$${varOf path}Path" "$out/${path}"
  '') (lib.attrNames files);
in
assert checkArgs "scripts.command" {
  name = word;
  subcommand = word;
  completions = check.bool;
} args;
pkgs.runCommandLocal name
  (
    fileVars
    // {
      inherit wrapper;
      passAsFile = [ "wrapper" ] ++ lib.attrNames fileVars;
      meta.mainProgram = name;
    }
  )
  ''
    install -D -m 555 "$wrapperPath" "$out/${bin}"
    ${pkgs.stdenvNoCC.shellDryRun} "$out/${bin}"
    ${copyFiles}
  ''
