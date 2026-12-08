# What the agents in the sandbox get: the paths that they read, the environment
# variables, and the network domains of each agent (the domains of all agents are in
# presets.nix). Review this file to see what an agent can reach. Each agent's own paths and ports are in agents.nix.
# sandbox.nix and network.nix use these values. A path of the user's home is `~` or
# `~/<path>` (home-paths.nix). See docs/agent-sandbox.md.
{
  config,
  lib,
  pkgs,
}:
let
  access = import ./lib.nix { inherit lib; };
  inherit (pkgs.stdenv.hostPlatform) isDarwin;

  # The agent's HOME. On Linux, the sandbox's home is at the user's home, except in the
  # home mode (`homeMode`): there, the user's home is at its path. On macOS, it
  # is at its own path (`Backend.Seatbelt` in agent-sandbox).
  agentHome = sandboxHome: homeMode: if isDarwin || homeMode then sandboxHome else "~";

  # macOS: the agents' TMPDIR (`Backend.Seatbelt`). Seatbelt cannot give them a /tmp of
  # their own, thus it is in their home. Short, because sockets go into it, and macOS
  # limits the path of a socket to about 100 bytes.
  darwinTmp = sandboxHome: "${agentHome sandboxHome false}/tmp";

  # macOS: the directory of scala-cli (SCALA_CLI_HOME, see `setEnv`). Its Bloop server
  # has its Unix sockets in it (network.nix). Short, because macOS limits the path of a
  # socket to about 100 bytes.
  darwinScalaCliHome = sandboxHome: "${agentHome sandboxHome false}/.scala-cli";

  # macOS: the directories in which the agent's programs make Unix sockets. nono's
  # profile lets the agent make them (network.nix). nono ignores a directory that does
  # not exist, thus agent-sandbox makes them before it starts nono (`Backend.Seatbelt`).
  # scala-cli's Bloop server: its own socket (bloop/) and one for each BSP connection
  # (bsp-sockets/).
  darwinSocketDirs = sandboxHome: [ "${darwinScalaCliHome sandboxHome}/data-local" ];
in
{
  # Linux: the paths of the system that the agents read, of all Linux systems. Where a
  # system does not have one, the sandbox shows an empty directory. nono refuses a
  # profile with a missing path (`Backend.Bubblewrap` in agent-sandbox). On macOS,
  # nono's base profile gives them.
  systemPaths = [
    "/usr"
    "/bin"
    "/lib64"
    "/etc"
    "/sys"

    # Also the socket of the Nix daemon, so `nix build` works.
    "/nix"

    # Most systems other than NixOS: /lib and /sbin (they often link to /usr), and the
    # programs that are not from the system's packages.
    "/lib"
    "/sbin"
    "/opt"

    # openSUSE: the CA certificates (/etc/ssl links to it).
    "/var/lib/ca-certificates"

    # With systemd-resolved (Ubuntu): /etc/resolv.conf links to a file in it. Without
    # it, nono's proxy cannot resolve names, and it answers each request with HTTP
    # status 502. With the listed domains, the agent cannot use the resolver: it is on
    # the loopback network of the system, and the agent has its own.
    "/run/systemd/resolve"

    # NixOS: the programs of the system (PATH), and nix-ld's loader (NIX_LD), which the
    # agents' programs need (nix/nixos.nix).
    "/run/current-system"
  ];

  # Linux: extra system directories that a mode with `system = true` reads (modes.nix).
  # The sandbox runs as the user, so files readable only by root stay unreadable.
  systemModePaths = [ "/var/log" ];

  # The paths of the user's home that all agents read: the default of
  # `programs.agent-sandbox.readOnly` (sandbox.nix).
  readOnly = [
    # The programs of Home Manager (git, jj, scala-cli, node, ...): PATH has it.
    "~/.nix-profile"
    "~/.config/nix"

    # Only the settings of git and jj in ~/.config (Home Manager writes them there).
    # ~/.gitconfig often has the credential helpers.
    "~/.config/git/config"
    "~/.config/git/ignore"
    "~/.config/jj/config.toml"
  ];

  # git runs the commands in these outside the sandbox too (hooks, core.fsmonitor,
  # aliases), so the agent cannot change them. jj keeps a repository's settings
  # outside of it (~/.config/jj/repos/).
  projectReadOnly = [
    ".git/config"
    ".git/hooks"
  ];

  # The installs in the agents' home (relative to it) that the agent cannot change:
  # the programs of the agents, which all sessions of all projects run (npm's
  # NPM_CONFIG_PREFIX, see `setEnv`). Only the install sandbox (`<agent>-install`)
  # writes them. The sandbox makes a directory that does not exist.
  installs = [
    ".local/lib/node_modules"
    ".local/bin"
  ];

  # Directories of the project that the agent cannot change, also when they do not
  # exist. A program outside the sandbox runs what they say, with no command from the
  # user: VS Code runs a task with `runOn: folderOpen` (tasks.json), and its
  # extensions run the programs in the settings (settings.json). On Linux, the
  # sandbox makes a directory that does not exist, and removes it after the agent
  # stops if it is still empty (`Backend.Bubblewrap` in agent-sandbox).
  projectFixedDirs = [ ".vscode" ];

  # The sandbox starts the agent with an empty environment (`--clearenv`) and
  # keeps only these. Not the variables of D-Bus, the ssh agent or the display
  # (DBUS_SESSION_BUS_ADDRESS, SSH_AUTH_SOCK, DISPLAY, WAYLAND_DISPLAY): with them,
  # the agent could start a program outside the sandbox.
  keepEnv = [
    # Where the shell finds the programs: Home Manager's profile and the system's,
    # which the sandbox shows read-only.
    "PATH"

    # The user's home. On Linux, the sandbox's home (`programs.agent-sandbox.home`) is at the
    # same path. On macOS, agent-sandbox sets HOME to the sandbox's home.
    "HOME"

    # The user's name, for the programs that show or need it.
    "USER"
    "LOGNAME"

    # The user's shell. The agents run their commands with it.
    "SHELL"

    # The kind of terminal, for the agent's text interface.
    "TERM"

    # The terminal program (for example, vscode). Claude Code finds VS Code's
    # terminal with it.
    "TERM_PROGRAM*"

    # The colors that the terminal can show, and its background color.
    "COLORTERM"
    "COLORFGBG"

    # Turn colors off or on in the programs' output.
    "NO_COLOR"
    "FORCE_COLOR"

    # The colors of ls.
    "LS_COLORS"

    # The language, the formats of dates and numbers, and the character encoding.
    # Without them, the programs use ASCII (the C locale).
    "LANG"
    "LANGUAGE"
    "LC_*"

    # The time zone, for the times in the output and in commits.
    "TZ"

    # The editor and the pager that git, jj and the agents start.
    "EDITOR"
    "VISUAL"
    "PAGER"

    # The options of less (the pager).
    "LESS"

    # The JDK of the Java build tools (scala-cli, coursier, Metals).
    "JAVA_HOME"

    # The Nix profiles. nix and Home Manager's programs find their files with it.
    "NIX_PROFILES"

    # NixOS: nix-ld runs the agents' programs (generic Linux programs) with these
    # (nix/nixos.nix).
    "NIX_LD*"

    # NixOS: the locales (LANG) of the programs from Nix.
    "LOCALE_ARCHIVE*"

    # The system's directories of settings and data (for example, the icons and
    # the MIME types).
    "XDG_CONFIG_DIRS"
    "XDG_DATA_DIRS"

    # Claude Code finds the IDE with CLAUDE_CODE_SSE_PORT and
    # ENABLE_IDE_INTEGRATION (VS Code's terminal sets them). The VS Code
    # extension (`claudeVscode`) tells the agent with these that it runs it.
    "CLAUDE_CODE_*"
    "CLAUDE_AGENT_SDK_*"
    "ENABLE_IDE_INTEGRATION"
  ]
  ++ lib.optionals (!isDarwin) [
    # The directories of the settings, data, caches and state. Home Manager's
    # settings are there. Not on macOS: there, they would be in the user's home, not
    # in the agent's.
    "XDG_CONFIG_HOME"
    "XDG_DATA_HOME"
    "XDG_CACHE_HOME"
    "XDG_STATE_HOME"

    # The directory of the session's sockets. The sandbox puts an empty directory
    # there, so programs that need it start. macOS does not have it.
    "XDG_RUNTIME_DIR"
  ];

  inherit
    agentHome
    darwinTmp
    darwinScalaCliHome
    darwinSocketDirs
    ;

  # The environment variables that the sandbox sets. `homeMode`: for the `-home`
  # commands.
  setEnv =
    sandboxHome: homeMode:
    let
      home = agentHome sandboxHome homeMode;
    in
    {
      # The agents' commands install Claude Code and Codex with npm into this prefix,
      # and set it for the agents' own updates (nix/lib/self-updating.nix). It is also the
      # prefix of a `npm install --global` in `agent-shell <agent>`.
      NPM_CONFIG_PREFIX = "${home}/.local";

      # nono comes from nixpkgs (`nonoPackage`), thus it must not look for
      # updates (update.nono.sh). The nono that starts the agent gets this environment
      # too.
      NONO_NO_UPDATE_CHECK = "1";

      # `nix build`, `nix run` and flake references in the sandbox, also when the
      # system's nix.conf does not turn them on (often on macOS and on Linux that is
      # not NixOS). `extra-`: the features of nix.conf stay.
      NIX_CONFIG = "extra-experimental-features = nix-command flakes";
    }
    // lib.optionalAttrs isDarwin {
      # Else Claude Code writes into /tmp/claude-<uid>, and the sandbox refuses that.
      CLAUDE_CODE_TMPDIR = darwinTmp sandboxHome;

      # On macOS, a Java program finds its home in the user database, not in HOME.
      # java-network.sh gives the JVM programs the agent's home in JDK_JAVA_OPTIONS. A
      # GraalVM native program (scala-cli) does not read JDK_JAVA_OPTIONS. These give
      # it its directories in the agent's home. Else it uses the user's home, and the
      # sandbox refuses that. The coursier paths are the defaults of the JVM programs
      # in the agent's home, thus all use one cache. java-network.sh gives scala-cli a
      # copy of SCALA_CLI_CONFIG for each session.
      SCALA_CLI_HOME = darwinScalaCliHome sandboxHome;
      SCALA_CLI_CONFIG = "${home}/Library/Application Support/ScalaCli/secrets/config.json";
      COURSIER_CACHE = "${home}/Library/Caches/Coursier/v1";
      COURSIER_ARCHIVE_CACHE = "${home}/Library/Caches/Coursier/arc";
      COURSIER_CONFIG_DIR = "${home}/Library/Application Support/Coursier";
    };

  # The domains of only one agent: its API, its login and its updates. Log in with
  # `<agent>-mode --open` (docs/agent-sandbox.md), thus here only the renewal of the
  # login. An API takes the requests of the model, thus the agent can send data there
  # with a key of its own. Only the paths of the model's requests take POST: not the
  # paths that keep data for the key's owner to read later (files, batches).
  agentDomains = with access; {
    claude = {
      # The API: the model's requests and the counts of tokens. GET: the account's
      # data and settings.
      "api.anthropic.com" =
        readOnly ++ allow [ "POST" ] "/v1/messages" ++ allow [ "POST" ] "/v1/messages/count_tokens";

      # The login (OAuth): the check before the login that the server answers (hello),
      # the login and its renewal (token), and the revocation of the token at /logout.
      "platform.claude.com" =
        allow [ "GET" ] "/v1/oauth/hello"
        ++ allow [ "POST" ] "/v1/oauth/token"
        ++ allow [ "POST" ] "/v1/oauth/token/revoke";

      "claude.ai" = readOnly;

      # Claude Code's catalog of the models (model-catalog/). It updates itself from npm.
      "downloads.claude.ai" = readOnly;
    };

    codex = {
      # The requests of the ChatGPT plan (the model's requests under codex/). Not
      # api.openai.com: Codex uses it only with an API key, and there an API key's
      # owner can read the requests later (`store`).
      "chatgpt.com" = readOnlyUnder "/backend-api/**" ++ allow [ "POST" ] "/backend-api/codex/**";

      # The renewal of the ChatGPT login (OAuth).
      "auth.openai.com" = allow [ "POST" ] "/oauth/token";
    };

    agy = {
      # The renewal of Google's login (OAuth).
      "accounts.google.com" = readOnly;
      "oauth2.googleapis.com" = allow [ "POST" ] "/token";

      # The API (Gemini Code Assist). All its methods are under /v1internal: (for
      # example, /v1internal:streamGenerateContent).
      "cloudcode-pa.googleapis.com" = readOnly ++ allow [ "POST" ] "/v1internal:*";
      "daily-cloudcode-pa.googleapis.com" = readOnly ++ allow [ "POST" ] "/v1internal:*";

      # Google's AI Code API: remote settings and license checks of agy. Read-only on
      # these two paths so agy loads its settings and plan without sending data out.
      "aicode.googleapis.com" =
        allow [ "GET" ] "/v1alpha:fetchConfig" ++ allow [ "GET" ] "/v1alpha:fetchLicenses";

      # Google's other APIs (the user's info). Read-only: with a token, an agent could
      # upload files (for example, to Drive).
      "www.googleapis.com" = readOnly;

      # Google's static files CDN: the plugin marketplaces of agy
      # (plugins/marketplace.json and plugins-partners/marketplace.json). Allowed
      # read-only under /antigravity/** so agy lists its plugins without access to
      # other static assets.
      "www.gstatic.com" = readOnlyUnder "/antigravity/**";

      # Google's Clearcut telemetry endpoint (usage logs of agy). Allowed on POST /log
      # so agy does not ask on every session. It goes to Google, the vendor that
      # already gets all prompts and code of agy.
      "play.googleapis.com" = allow [ "POST" ] "/log";

      # The updates: the site, the updater's service, and the releases in Google
      # Cloud Storage. That domain has all buckets, also buckets that an agent could
      # write to. Thus only its own bucket.
      "antigravity.google" = readOnly;
      "antigravity-cli-auto-updater-974169037036.us-central1.run.app" = readOnly;
      "storage.googleapis.com" = readOnlyUnder "/antigravity-public/**";
    };
  };

  # The domains of one agent where the agent can send data to other persons. The
  # home mode does not get them: there, the agent reads all of the user's home.
  sharingDomains = with access; {
    claude = {
      # The claude.ai connectors (MCP): POST sends a request, GET receives the events.
      # The connectors themselves can send data out (for example, a message in Slack),
      # as the user set them up on claude.ai.
      "mcp-proxy.anthropic.com" = allow [
        "GET"
        "POST"
      ] "/**";
    };
  };

  # The default of `programs.agent-sandbox.homeHidden` (sandbox.nix): the paths of the
  # user's home that the home mode does not show, relative to the
  # home: credentials, keys, browser profiles and shell histories, which are often not
  # encrypted. The agent sends what it reads to the API of its vendor. On Linux, a
  # directory shows as empty and a file as empty. On macOS, the agent cannot read them.
  # The agent cannot see the files in them, thus it cannot tell their size either.
  homeHidden = [
    # ssh, GnuPG, pass, and the keyrings of GNOME and KDE.
    ".ssh"
    ".gnupg"
    ".password-store"
    ".local/share/keyrings"
    ".local/share/kwalletd"

    # The logins of command-line tools and clouds.
    ".config/gh"
    ".config/sops"
    ".config/rclone"
    ".config/gcloud"
    ".aws"
    ".azure"
    ".kube"
    ".docker/config.json"
    ".netrc"
    ".git-credentials"
    ".npmrc"
    ".pypirc"
    ".cargo/credentials"
    ".cargo/credentials.toml"
    ".m2/settings.xml"
    ".ivy2/.credentials"
    ".sbt/.credentials"

    # The logins of the agents outside the sandbox (before `<agent>-move-settings`).
    ".claude/.credentials.json"
    ".codex/auth.json"
    ".gemini/oauth_creds.json"

    # Shell and REPL histories: a command line can have a token.
    ".bash_history"
    ".zsh_history"
    ".zhistory"
    ".local/share/fish/fish_history"
    ".python_history"
    ".node_repl_history"
    ".psql_history"
    ".mysql_history"
    ".sqlite_history"
    ".scala_history"

    # Mail, and the browsers' cookies and passwords.
    ".thunderbird"
  ]
  ++ (
    if isDarwin then
      [
        "Library/Keychains"
        "Library/Cookies"
        "Library/Mail"
        "Library/Messages"
        "Library/Safari"
        "Library/Application Support/Firefox"
        "Library/Application Support/Google/Chrome"
        "Library/Application Support/Chromium"
        "Library/Application Support/BraveSoftware"
        "Library/Application Support/Microsoft Edge"
      ]
    else
      [
        ".mozilla"
        ".config/google-chrome"
        ".config/chromium"
        ".config/BraveSoftware"
        ".config/microsoft-edge"
        ".config/vivaldi"
      ]
  );

  # What Claude Code can do only when its setting `programs.agent-sandbox.claude.<name>` is on:
  # the setting's description, and the requests that the proxy then lets through. Each
  # path also without `/**`: `/**` does not match the path itself.
  claudeFeatures = with access; {
    # Claude Code registers the machine as an environment, creates a session, polls
    # for its work, and sends the events of the session to claude.ai.
    remoteControl = {
      description = ''
        Claude Code's Remote Control (/remote-control). Risk: the session sends all of
        the conversation to claude.ai, and a person with your claude.ai login can make
        the agent run commands (docs/agent-sandbox.md)
      '';

      domains."api.anthropic.com" =
        lib.concatMap
          (allow [
            "POST"
            "PUT"
            "PATCH"
            "DELETE"
          ])
          [
            "/v1/environments"
            "/v1/environments/**"
            "/v1/sessions"
            "/v1/sessions/**"
            "/v1/code/sessions"
            "/v1/code/sessions/**"
            "/v1/session_ingress"
            "/v1/session_ingress/**"
          ]
        # The organization can let only its trusted devices use Remote Control. Claude
        # Code enrolls the machine as one.
        ++ allow [ "POST" ] "/api/auth/trusted_devices";
    };

    # The Artifact tool: claude.ai's MCP server for artifacts.
    artifacts = {
      description = ''
        Claude Code's artifacts (claude.ai's MCP server for them). Risk: the agent can
        put data of the project into a page on claude.ai, and that page can be shared
        (docs/agent-sandbox.md)
      '';

      domains."api.anthropic.com" =
        allow [ "POST" ] "/api/artifacts/mcp" ++ allow [ "POST" ] "/api/artifacts/mcp/**";
    };

    # `*` is the key of the client (`sdk-...`).
    featureFlags = {
      description = ''
        Claude Code's feature flags. Without them, Claude Code uses the default value of
        each flag. Risk: Anthropic can change how Claude Code works, without an update
        (docs/agent-sandbox.md)
      '';

      domains."api.anthropic.com" =
        allow [ "POST" ] "/api/eval/*" ++ allow [ "POST" ] "/api/eval-authed/*";
    };

    telemetry = {
      description = ''
        Claude Code's telemetry: the events and metrics of its use, sent to Anthropic and
        to Datadog. Risk: Datadog, a third party, gets them too (docs/agent-sandbox.md)
      '';

      domains = {
        "api.anthropic.com" =
          allow [ "POST" ] "/api/event_logging/**" ++ allow [ "POST" ] "/api/claude_code/metrics";

        # Anthropic's account at Datadog: the logs of Claude Code.
        "http-intake.logs.us5.datadoghq.com" = allow [ "POST" ] "/api/v2/logs";
      };
    };
  };

  # What Antigravity CLI can do only when its setting `programs.agent-sandbox.agy.<name>`
  # is on: the setting's description, and the requests that the proxy then lets through.
  agyFeatures = with access; {
    # Antigravity CLI's Remote Control: the session connects to Google's webchannel so
    # a remote client can read the conversation and send prompts.
    remoteControl = {
      description = ''
        Antigravity CLI's Remote Control. Risk: the session sends all of the
        conversation to Google's webchannel, and a person with your Google login can
        make the agent run commands (docs/agent-sandbox.md)
      '';

      domains."jetski-webchannel.googleapis.com" = allow [
        "GET"
        "POST"
      ] "/**";
    };
  };

  # The login pages of each agent: URLs without the query. The agent can open a URL
  # of these pages in the user's browser, outside the sandbox (`Opener` in
  # agent-sandbox). The browser is not in the sandbox. Thus each page is a way for the
  # agent to send data out (in the URL's query), but only to the login of its vendor.
  loginPages = {
    # The login with the claude.ai plan, and with an API key of the Claude Console.
    claude = [
      "https://claude.com/cai/oauth/authorize"
      "https://platform.claude.com/oauth/authorize"
    ];

    codex = [ "https://auth.openai.com/oauth/authorize" ];

    agy = [
      "https://accounts.google.com/o/oauth2/auth"
      "https://accounts.google.com/o/oauth2/v2/auth"
    ];
  };

  # For a login page, the page that shows the code of the login. With nono, the browser
  # cannot reach the agent's localhost. Thus a login that would return there gets this
  # page, and the user pastes its code into the agent (`codePages` in agent-open-url).
  loginCodePages = {
    # Claude Code's own page for its "Paste code here" prompt.
    claude = lib.genAttrs [
      "https://claude.com/cai/oauth/authorize"
      "https://platform.claude.com/oauth/authorize"
    ] (_: "https://platform.claude.com/oauth/code/callback");
  };

  # Default rules of the approval dialog for each agent (`approvals.nix`). They apply to
  # every instance of the agent (also its profiles), and user rules in
  # `programs.agent-sandbox.approvals.rules` can override them.
  agentApprovalRules = {
    agy =
      # Google's user-content CDN for account profile pictures (/a/**). Denied because
      # agy in a terminal does not need an avatar. Denying stops the approval dialog
      # from asking. Google serves avatars from lh3 through lh6, so all four stay denied.
      lib.genAttrs
        [
          "lh3.googleusercontent.com:443"
          "lh4.googleusercontent.com:443"
          "lh5.googleusercontent.com:443"
          "lh6.googleusercontent.com:443"
        ]
        (_: {
          deny = [ { } ];
        });
  };
}
