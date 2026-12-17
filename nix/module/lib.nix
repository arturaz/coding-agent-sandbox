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

  # All requests: each method, each path. Use it only for a domain where the agent
  # cannot send data to a person other than the user.
  any = allow methods "/**";
in
{
  # Only the requests that match (`allow`, `readOnly`: GET and HEAD). For these, the
  # proxy decrypts the HTTPS traffic with a CA of its own. The programs trust it
  # through SSL_CERT_FILE, NODE_EXTRA_CA_CERTS or GIT_SSL_CAINFO, which nono sets. Nix
  # reads NIX_SSL_CERT_FILE first, thus the sandbox does not keep it (`keepEnv`,
  # sandbox-settings.nix).
  inherit allow readOnlyUnder any;
  readOnly = readOnlyUnder "/**";

  # The domains, each with the requests that the proxy lets through.
  type = types.attrsOf (types.nonEmptyListOf endpoint);

  # A domain name, as a regex (`builtins.match`).
  domainRegex = "[a-z0-9-]+([.][a-z0-9-]+)+";

  # The domains of each attrset of `domainSets`. The requests of a domain join.
  merge = domainSets: lib.zipAttrsWith (_: lib.concatLists) domainSets;

  # nono's `allow_domain`. A domain of `tunnels` (`programs.agent-sandbox.tunnels`) is
  # a plain host: the proxy does not decrypt its HTTPS traffic, thus it has no request
  # rules.
  render =
    tunnels:
    lib.mapAttrsToList (
      domain: endpoints:
      if lib.elem domain tunnels then
        domain
      else
        {
          inherit domain endpoints;
        }
    );

  # The domains with the requests that the proxy lets through, for agent-sandbox
  # (`DomainAccess`). The proxy lets all requests to a domain of `tunnels` through.
  requests =
    tunnels:
    lib.mapAttrsToList (
      domain: endpoints: {
        inherit domain;
        endpoints = if lib.elem domain tunnels then any else endpoints;
      }
    );
}
