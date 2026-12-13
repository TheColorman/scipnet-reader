{
  perSystem =
    {
      config,
      lib,
      pkgs,
      ...
    }:
    {
      packages = lib.optionalAttrs (pkgs.stdenv.hostPlatform.system == "x86_64-linux") {
        default = config.packages.scipnet-reader;
        scipnet-reader-unsigned-release = config.packages.scipnet-reader.override { release = true; };
        release-apksigner = pkgs.writeShellApplication {
          name = "release-apksigner";
          runtimeInputs = [ pkgs.jdk17 ];
          text = ''
            exec ${config.packages.scipnet-reader.buildSdk}/libexec/android-sdk/build-tools/35.0.0/apksigner "$@"
          '';
        };
      };
      checks = lib.optionalAttrs (config.packages ? scipnet-reader) {
        apk =
          pkgs.runCommand "scipnet-reader-apk-check"
            {
              nativeBuildInputs = [
                pkgs.unzip
                pkgs.jdk17
              ];
            }
            ''
              unzip -t ${config.packages.scipnet-reader}/scipnet-reader.apk
              unzip -l ${config.packages.scipnet-reader}/scipnet-reader.apk | grep -q classes.dex
              ${config.packages.scipnet-reader.buildSdk}/libexec/android-sdk/build-tools/35.0.0/apksigner \
                verify --verbose ${config.packages.scipnet-reader}/scipnet-reader.apk
              touch "$out"
            '';
      };
    };
}
