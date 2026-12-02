# The access that nono's proxy gives to a network domain (sandbox-settings.nix).
{ lib }:
let
  inherit (lib) types;

  methods = [
    "GET"
    "HEAD"
    "POST"
    "PUT"
    "PATCH"
    "DELETE"
  ];

  endpoint = types.submodule {
    options = {
      method = lib.mkOption {
        type = types.enum methods;

        description = "The HTTP method of the request.";
      };

      path = lib.mkOption {
        type = types.strMatching "/.*";

        description = ''
          The path of the request: `*` is one segment, `**` is zero or more segments.
        '';
      };
    };
  };

  # Only the requests with one of `methods` and a path that matches `path`.
  allow =
    methods: path:
    map (method: {
      inherit method path;
    }) methods;

  readOnlyUnder = allow [
    "GET"
    "HEAD"
  ];
in
{
  # Only the requests that match (`allow`, `readOnly`: GET and HEAD). For these, the
  # proxy decrypts the HTTPS traffic with a CA of its own. The programs trust it
  # through SSL_CERT_FILE, NODE_EXTRA_CA_CERTS or GIT_SSL_CAINFO, which nono sets. Nix
  # reads NIX_SSL_CERT_FILE first, thus the sandbox does not keep it (`keepEnv`,
  # sandbox-settings.nix).
  inherit allow readOnlyUnder;
  readOnly = readOnlyUnder "/**";

  # All requests: each method, each path. Use it only for a domain where the agent
  # cannot send data to a person other than the user.
  any = allow methods "/**";

  # The domains, each with the requests that the proxy lets through.
  type = types.attrsOf (types.nonEmptyListOf endpoint);

  # The domains of each attrset of `domainSets`. The requests of a domain join.
  merge = domainSets: lib.zipAttrsWith (_: lib.concatLists) domainSets;

  # nono's `allow_domain`.
  render = lib.mapAttrsToList (
    domain: endpoints: {
      inherit domain endpoints;
    }
  );
}
