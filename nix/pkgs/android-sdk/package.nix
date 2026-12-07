{ androidenv }:
let
  buildToolsVersion = "35.0.0";
  composition = androidenv.composeAndroidPackages {
    platformVersions = [ "35" ];
    buildToolsVersions = [ buildToolsVersion ];
    abiVersions = [ "x86_64" ];
    systemImageTypes = [ "default" ];
    includeEmulator = true;
    includeSystemImages = true;
    includeCmake = false;
    toolsVersion = null;
  };
in
composition.androidsdk.overrideAttrs (previous: {
  meta = previous.meta // {
    platforms = [ "x86_64-linux" ];
  };
  passthru = (previous.passthru or { }) // {
    inherit buildToolsVersion;
  };
})
