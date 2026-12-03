# A check of packages/nono/fallback-route.patch, with nono alone (no agent-sandbox):
# an `allow_domain` entry `*` with an endpoint policy that asks the approval backend
# about each request. A server has HTTPS for the domains of the test.
# nono-fallback.py checks that a listed domain keeps its tunnel or its own rules, and
# that a request to another domain asks, with its method and path.
{ pkgs, nono }:
let
  inherit (pkgs) lib;
  domains = [
    "plain.test"
    "rules.test"
    "unlisted.test"
    "other.test"
  ];

  # A CA of the test, and the server's certificate for all domains.
  certs = pkgs.runCommand "nono-fallback-certs" { nativeBuildInputs = [ pkgs.openssl ]; } ''
    mkdir "$out" && cd "$out"
    openssl req -x509 -newkey rsa:2048 -nodes -days 3650 -subj /CN=test-ca -keyout ca.key -out ca.crt \
      -addext basicConstraints=critical,CA:TRUE -addext keyUsage=critical,keyCertSign
    openssl req -newkey rsa:2048 -nodes -subj /CN=plain.test -keyout server.key -out server.csr
    echo "subjectAltName=${lib.concatMapStringsSep "," (d: "DNS:${d}") domains}" > ext
    openssl x509 -req -in server.csr -CA ca.crt -CAkey ca.key -CAcreateserial -days 3650 \
      -extfile ext -out server.crt
  '';

  profile = pkgs.writeText "nono-fallback.json" (
    builtins.toJSON {
      meta.name = "nono-fallback";

      filesystem = {
        allow = [
          "/tmp"
          "/dev"
        ];

        read = [
          "/nix"
          "/etc"
          "/run/current-system"
          "/proc"
          "/sys"
        ];
      };

      network = {
        allow_domain = [
          "plain.test"

          {
            domain = "rules.test";
            endpoints = [
              {
                method = "GET";
                path = "/ok/**";
              }
            ];
          }

          # The fallback: all other domains.
          {
            domain = "*";

            endpoint_policy = {
              approve = [
                {
                  method = "*";
                  path = "/**";
                }
              ];

              default.decision = "deny";
            };
          }
        ];

        approval_backends.hook = {
          type = "webhook";
          url = "unix:///run/approve/sock";
          timeout_secs = 30;
        };

        approval_defaults.backend = "hook";
      };
    }
  );

  webhook = pkgs.writers.writePython3 "approval-webhook" { flakeIgnore = [ "E501" ]; } (
    builtins.readFile ./approval-webhook.py
  );
in
pkgs.testers.runNixOSTest {
  name = "nono-fallback";

  nodes.server = {
    networking.firewall.allowedTCPPorts = [ 443 ];

    services.nginx = {
      enable = true;

      virtualHosts.test = {
        serverName = lib.head domains;
        serverAliases = lib.tail domains;
        onlySSL = true;
        sslCertificate = "${certs}/server.crt";
        sslCertificateKey = "${certs}/server.key";
        locations."/".return = "200 'ok\\n'";
      };
    };
  };

  nodes.machine =
    { nodes, ... }:
    {
      networking.hosts.${nodes.server.networking.primaryIPAddress} = domains;
      security.pki.certificateFiles = [ "${certs}/ca.crt" ];

      environment.systemPackages = [
        nono
        pkgs.curl
      ];

      environment.etc."nono-fallback.json".source = profile;

      systemd.services.approval-webhook = {
        wantedBy = [ "multi-user.target" ];
        serviceConfig.RuntimeDirectory = "approve";

        script = ''
          exec ${lib.getExe pkgs.socat} UNIX-LISTEN:/run/approve/sock,fork,mode=666 \
            EXEC:"${webhook} /tmp/asked /tmp/answer",stderr
        '';
      };
    };

  testScript = builtins.readFile ./nono-fallback.py;
}
