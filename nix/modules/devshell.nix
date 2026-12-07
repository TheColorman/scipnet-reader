{
  perSystem =
    {
      config,
      lib,
      pkgs,
      ...
    }:
    let
      android = import ../lib/android-tools.nix {
        inherit pkgs;
        sdk = config.packages.android-sdk;
      };
    in
    {
      devShells = lib.optionalAttrs (config.packages ? android-sdk) {
        default = pkgs.mkShell (android.env // { inherit (android) packages; });
      };
    };
}
