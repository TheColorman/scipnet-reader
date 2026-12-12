{
  perSystem =
    {
      config,
      lib,
      pkgs,
      ...
    }:
    let
      sdk = config.packages.android-sdk;
      android = import ../lib/android-tools.nix { inherit pkgs sdk; };
      mkApp =
        name: description: packages: script:
        let
          runner = pkgs.writeShellApplication {
            inherit name;
            runtimeInputs = packages ++ [
              pkgs.coreutils
              pkgs.gnugrep
              pkgs.gnused
              pkgs.util-linux
            ];
            runtimeEnv =
              android.env
              // {
                SCIPNET_AVD_NAME = "scipnet-api${sdk.platformVersion}";
                SCIPNET_AVD_IMAGE = sdk.emulatorImage;
              }
              // lib.optionalAttrs (name == "scipnet-demo") {
                SCIPNET_APK = "${config.packages.scipnet-reader}/scipnet-reader.apk";
                SCIPNET_APKSIGNER = "${sdk}/libexec/android-sdk/build-tools/${sdk.buildToolsVersion}/apksigner";
              };
            text = builtins.readFile ../scripts/android-avd.sh + "\n" + builtins.readFile script;
          };
        in
        {
          type = "app";
          program = lib.getExe runner;
          meta = { inherit description; };
        };
    in
    {
      apps = lib.optionalAttrs (config.packages ? android-sdk) {
        demo = mkApp "scipnet-demo" "Build and launch SCiPNET Reader on its emulator" [
          sdk
          pkgs.jdk17
        ] ../scripts/demo.sh;
        emulator = config.apps.demo;
        emulator-only = mkApp "scipnet-emulator" "Start the SCiPNET Reader emulator" [
          sdk
        ] ../scripts/emulator.sh;
      };
    };
}
