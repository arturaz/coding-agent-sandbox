# Builds a Scala Native program of scala-cli (a project.scala and source directories),
# each script a subcommand of it. Used by packages/agent-sandbox.nix (and by programs
# of other repositories that use this library).
#
# The build has two steps, because Nix builds without network access:
#   - `deps`: what scala-cli downloads (the libraries, the Scala compiler, Scala Native's
#     plugin, runtime and linker) into a Coursier cache. It is a fixed-output
#     derivation, and `depsHash` pins its content. After a change to project.scala's
#     dependencies (or Scala / Scala Native versions), the build fails with a hash
#     mismatch. Put the hash that it got into `depsHash`.
#   - the binary: scala-cli without network (`--offline`), from a copy of that cache.
{
  lib,
  stdenv,
  clangStdenv,
  scala-cli,
  jdk25,
  which,
}:

{
  # The program's name: its binary, bin/<name>.
  name,
  # The directory of project.scala.
  root,
  # The directories of the sources, relative to `root`.
  dirs,
  depsHash,
  description,
  # The C libraries that the program links (zlib for java.util.zip, ...).
  buildInputs ? [ ],
}@args:
let
  inherit (import ../nix/lib/checks.nix { inherit lib; }) check checkArgs;

  # The JDK that the compiler and the Scala Native linker run on (the binary does not).
  # project.scala has no `using jvm`, thus the build gives it with --java-home. The
  # newest LTS release, as JAVA_HOME of a developer usually is.
  jdk = jdk25;

  # Only the files that the build reads, so another change to the repository rebuilds
  # nothing.
  src = lib.fileset.toSource {
    inherit root;

    fileset = lib.fileset.unions (
      [ (root + "/project.scala") ]
      ++ map (dir: lib.fileset.fileFilter (file: file.hasExt "scala") (root + "/${dir}")) dirs
    );
  };

  # scala-cli keeps its own state in the home directory. Coursier's cache is separate.
  # On macOS, scala-cli and Coursier find the home directory from the user database, not
  # from HOME. The build user's home there is /var/empty, where they cannot write. Thus
  # their variables give them directories in the build directory.
  # --suppress-outdated-dependency-warning: without it, scala-cli looks up the newest
  # version of each dependency (its maven-metadata.xml). That file would go into `deps`
  # and change its hash with every release upstream.
  # Linux: without it, the linker marks the stack executable (an assembler file of
  # Scala Native's GC lacks the note), and under MemoryDenyWriteExecute no thread can be
  # started. macOS's linker does not know the option.
  linking = lib.optionalString stdenv.hostPlatform.isLinux "--native-linking -Wl,-z,noexecstack";

  # The `using exclude` directives of project.scala go out first. They are for a build
  # of the whole checkout (an editor, `scala-cli compile .`). The source here has only
  # the files of `dirs`, thus they exclude nothing. And scala-cli refuses them here: it
  # takes a directory as the project only when its owner is the owner of the home
  # directory, and the build user's home (on macOS) is not its own.
  scalaCli = ''
    sed -i '/^\/\/> using exclude /d' project.scala
    export HOME=$TMPDIR/home
    export SCALA_CLI_HOME=$HOME/scala-cli
    export COURSIER_ARCHIVE_CACHE=$HOME/coursier-archives
    export COURSIER_CONFIG_DIR=$HOME/coursier-config
    scala-cli --power package --server=false --java-home ${jdk} \
      --suppress-outdated-dependency-warning ${linking} \
      project.scala ${lib.escapeShellArgs dirs} -o ${lib.escapeShellArg name} -f'';

  # project.scala's directives (dependencies, versions, platform), in the name of
  # `deps`. Nix uses a fixed-output derivation's output again while its name and hash
  # stay the same. Without this, a changed dependency would build against the old
  # download (and fail offline) instead of failing with a hash mismatch.
  directives = builtins.substring 0 16 (
    builtins.hashString "sha256" (
      lib.concatStringsSep "\n" (
        lib.filter (lib.hasPrefix "//> using") (
          lib.splitString "\n" (builtins.readFile (root + "/project.scala"))
        )
      )
    )
  );

  deps = clangStdenv.mkDerivation {
    name = "${name}-deps-${directives}";
    inherit src buildInputs;

    # Scala Native finds clang with `which`.
    nativeBuildInputs = [
      scala-cli
      which
    ];

    dontConfigure = true;

    # The whole build (also the linking), so it contains all that the later steps fetch.
    buildPhase = ''
      runHook preBuild
      export COURSIER_CACHE=$out
      ${scalaCli}
      runHook postBuild
    '';

    # Coursier's lock files, and the version lists (maven-metadata.xml) that scala-cli
    # reads while it packages (Scala's, for its newest release), with Coursier's files
    # about them (`.maven-metadata.xml__sha1`, ...). These change with every release
    # upstream, and the offline build does not need them.
    installPhase = ''
      find $out \( -name '*.lock' -o -name '*maven-metadata*' \) -delete
      find $out -type d -empty -delete
    '';

    dontFixup = true;
    outputHashMode = "recursive";
    outputHashAlgo = "sha256";
    outputHash = depsHash;
  };
in
assert checkArgs "scala-native.nix" {
  name = check.matching "a word of letters, digits and -" "[a-z0-9-]+";
  root = check.matching "a path" "/.*";
  dirs = check.listOf (check.matching "a relative path" "[^/].*");
  depsHash = check.matching "an SRI hash" "sha256-.+";
  description = check.text;
  buildInputs = check.list;
} (args // { root = toString root; });
clangStdenv.mkDerivation {
  pname = name;
  version = "0";
  inherit src buildInputs;

  nativeBuildInputs = [
    scala-cli
    which
  ];

  dontConfigure = true;

  buildPhase = ''
    runHook preBuild
    export COURSIER_CACHE=$TMPDIR/coursier
    cp -r ${deps} $COURSIER_CACHE
    chmod -R u+w $COURSIER_CACHE
    ${scalaCli} --offline
    runHook postBuild
  '';

  installPhase = ''
    runHook preInstall
    install -Dm755 ${lib.escapeShellArg name} $out/bin/${lib.escapeShellArg name}
    runHook postInstall
  '';

  # Check that every subcommand starts: their --help.
  doInstallCheck = true;

  installCheckPhase = ''
    $out/bin/${lib.escapeShellArg name} --help-all >/dev/null
  '';

  passthru = { inherit deps; };

  meta = {
    inherit description;
    mainProgram = name;

    platforms = [
      "x86_64-linux"
      "aarch64-linux"
      "aarch64-darwin"
    ];
  };
}
