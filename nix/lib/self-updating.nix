# Commands that run a vendor's program from `prefix`/bin (by default the user's
# ~/.local/bin). On the first use, each command installs the program into `prefix`.
# After that, the program updates itself there, and where `prefix`/bin is earlier in
# PATH, it shadows this command. In the agents' sandbox, the program cannot change
# its install, and the sandbox updates it (`install`, below). Claude Code and Codex install from npm, and update
# themselves with npm into NPM_CONFIG_PREFIX, which the command sets to `prefix`. Used
# by nix/module/agents.nix (in the sandbox, and `<agent>-unsandboxed`), and by the
# flake's `lib.selfUpdating` for agents without a sandbox (for example, in a VM).
#
# Each command also has `install`, for the sandbox, which installs and updates the
# program from outside the sessions (`agents.<name>.install` in nix/module/default.nix):
# - program: a command with the arguments `install [<version>]` (installs the
#   program, or that version of it) and `versions` (shows the installed version on
#   one line, then the latest version).
# - installed: the program's file in the home (relative to it), when `prefix` is in
#   the home.
# - versions: whether `program` has `versions`.
{ pkgs }:
let
  inherit (pkgs) lib;

  # `prefix`, relative to the home. Null when it is not in the home.
  inHome = prefix: if lib.hasPrefix "$HOME/" prefix then lib.removePrefix "$HOME/" prefix else null;

  mk =
    {
      # The command, and the name of the program in `prefix`/bin.
      name,
      # The program's name in the message.
      title,
      # The directory that the program installs into. Shell text: it can use $HOME.
      prefix ? "$HOME/.local",
      # The URL of the vendor's installer (a bash script). Optional when `installCommand`
      # is given.
      installer ? null,
      # The shell command that installs the program into `prefix`. Defaults to piping
      # `installer` into bash.
      installCommand ? "curl -fsSL ${installer} | bash",
      # Programs that `installCommand` needs on PATH.
      runtimeInputs ? (
        with pkgs;
        [
          bash
          coreutils
          curl
        ]
      ),
      # The environment variables of the program. Shell text: they can use $HOME.
      env ? { },
      # Shell commands before the check for the program (`$real`).
      before ? "",
      # The arguments before the user's.
      args ? [ ],
      # The shell command that shows the installed version, then the latest one. Null:
      # there is no version to compare.
      versionsCommand ? null,
      # The install sandbox's command (`install.program`), if not one from
      # `installCommand` and `versionsCommand`.
      installProgram ? null,
    }:
    pkgs.writeShellApplication {
      inherit name runtimeInputs;

      text = ''
        ${lib.concatStrings (lib.mapAttrsToList (n: v: "export ${n}=\"${v}\"\n") env)}
        real="${prefix}/bin/${name}"
        ${before}
        if [ ! -x "$real" ]; then
          echo "${title} is not installed for $USER. Installing it into ${prefix} ..." >&2
          ${installCommand}
        fi
        exec "$real" ${lib.escapeShellArgs args} "$@"
      '';
    }
    // {
      install = {
        program =
          if installProgram != null then
            installProgram
          else
            pkgs.writeShellApplication {
              name = "${name}-install";
              inherit runtimeInputs;

              text = ''
                ${lib.concatStrings (lib.mapAttrsToList (n: v: "export ${n}=\"${v}\"\n") env)}
                # The version for `installCommand`. An installer without versions
                # ignores it.
                export version="''${2:-}"
                case "''${1:-}" in
                  install) ${installCommand} ;;
                  versions) ${
                    if versionsCommand == null then "echo 'No version to compare.' >&2; exit 1" else versionsCommand
                  } ;;
                  *) echo "Usage: ${name}-install install [<version>] | versions" >&2; exit 2 ;;
                esac
              '';
            };

        installed = if inHome prefix == null then null else "${inHome prefix}/bin/${name}";
        versions = installProgram != null || versionsCommand != null;
      };
    };

  # A program from the npm package `package`. It updates itself with npm into
  # NPM_CONFIG_PREFIX. `nodejs` gives npm, and it is first in the program's PATH.
  npm =
    {
      package,
      nodejs,
      prefix,
      env ? { },
      ...
    }@args:
    mk (
      removeAttrs args [
        "package"
        "nodejs"
      ]
      // {
        runtimeInputs = [ nodejs ];

        # `$version`: the version that `install` gets, or empty for the latest.
        installCommand = ''npm install --global "${package}''${version:+@$version}"'';
        versionsCommand = ''
          node -p "require(process.env.NPM_CONFIG_PREFIX + '/lib/node_modules/${package}/package.json').version"
          npm view ${package} version
        '';
        env = env // {
          NPM_CONFIG_PREFIX = prefix;
        };
      }
    );
in
{
  inherit mk;

  claude =
    {
      nodejs,
      prefix ? "$HOME/.local",
      env ? { },
      args ? [ ],
    }:
    npm {
      name = "claude";
      title = "Claude Code";
      package = "@anthropic-ai/claude-code";
      inherit nodejs prefix args;

      # Claude Code tells the user to move from npm to its native build. This repo
      # installs all agents with npm, into a prefix of its own choice: the native
      # installer always uses ~/.local.
      env = env // {
        DISABLE_INSTALLATION_CHECKS = "1";
      };

      # The native build (Claude Code's own installer, or an older version of this
      # command) is a link in bin/ to share/claude. npm cannot install over it.
      before = ''
        if [[ -L "$real" && "$(readlink "$real")" == */share/claude/versions/* ]]; then
          echo "Deleting the native build of Claude Code in ${prefix}: it installs with npm now." >&2
          rm -rf -- "$real" "${prefix}/share/claude"
        fi
      '';
    };

  # `agy.override { args = [ ... ]; }` gives it arguments.
  agy = lib.makeOverridable (
    {
      args ? [ ],
    }:
    mk {
      name = "agy";
      title = "The Antigravity CLI";
      installer = "https://antigravity.google/cli/install.sh";
      inherit args;

      # It can update agy too, and show its versions.
      installProgram = pkgs.writeShellApplication {
        name = "agy-install";

        runtimeInputs = with pkgs; [
          bash
          coreutils
          curl
          gnused
          gnugrep
          gnutar
          gzip
        ];

        text = builtins.readFile ./agy-install.sh;
      };
    }
  ) { };

  codex =
    {
      nodejs,
      prefix ? "$HOME/.local",
      args ? [ ],
    }:
    npm {
      name = "codex";
      title = "Codex";
      package = "@openai/codex";
      inherit nodejs prefix args;
    };
}
