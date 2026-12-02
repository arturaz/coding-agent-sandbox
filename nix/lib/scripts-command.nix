# A command that runs a subcommand of a program of packages/scala-native.nix (for
# example, `agent-sandbox`) with its settings: a wrapper that runs `<program>
# <subcommand> --config <file>`, where Nix wrote the settings (JSON) into the file. It
# sets SCRIPTS_COMMAND to its own path (`Proc.execSelfWithSudo`). nix/module/ makes
# the agents' commands with it. `passArgs = true` puts `--`
# before the command's arguments, so the subcommand gets them all as they are (also
# the ones that start with `-`) and gives them to the program that it runs.
#
# Without `passArgs`, the command also has a bash and a zsh completion: they ask the
# program (`<program> --complete <subcommand> [--config <file>] <words...>`,
# agent-sandbox/scala/lib/Completion.scala) what the word under the cursor can be: an option, a
# subcommand or a value of an argument. The values can come from the settings (the
# modes of agent-mode). Where the program offers nothing (a free-form argument), the
# shell completes file names.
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
}@args:
let
  inherit (import ./checks.nix { inherit lib; }) check checkArgs;
  # The name is also in the name of the completion's bash function.
  word = check.matching "a word of letters, digits, - and _" "[A-Za-z0-9_-]+";

  # `--config <file> `, or nothing without settings.
  config = lib.optionalString (
    settings != null
  ) "--config ${pkgs.writeText "${name}.json" (builtins.toJSON settings)} ";

  program = pkgs.writeShellApplication {
    inherit name runtimeInputs;

    text = ''
      export SCRIPTS_COMMAND="$0"
      exec ${lib.getExe package} ${subcommand} ${config}${lib.optionalString passArgs "-- "}"$@"
    '';
  };

  # bash-completion loads it when the user first presses Tab after `name`.
  bashCompletion = pkgs.writeTextFile {
    name = "${name}-completion";
    destination = "/share/bash-completion/completions/${name}";

    text = ''
      _scripts_complete_${name}() {
        local IFS=$'\n'
        COMPREPLY=($(${lib.getExe package} --complete ${subcommand} ${config}"''${COMP_WORDS[@]:1:COMP_CWORD}" 2>/dev/null))
      }
      complete -o default -F _scripts_complete_${name} ${name}
    '';
  };

  # zsh's compinit finds it in the profile's share/zsh/site-functions. One candidate per
  # line.
  zshCompletion = pkgs.writeTextFile {
    name = "${name}-zsh-completion";
    destination = "/share/zsh/site-functions/_${name}";

    text = ''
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
in
assert checkArgs "scripts.command" {
  name = word;
  subcommand = word;
} args;
if passArgs then
  program
else
  pkgs.symlinkJoin {
    inherit name;
    paths = [
      program
      bashCompletion
      zshCompletion
    ];
    meta.mainProgram = name;
  }
