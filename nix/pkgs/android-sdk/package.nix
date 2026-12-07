{ androidenv }:
let
  buildToolsVersion = "35.0.0";
  platformVersion = "35";
  imageType = "default";
  imageAbi = "x86_64";
  composition = androidenv.composeAndroidPackages {
    platformVersions = [ platformVersion ];
    buildToolsVersions = [ buildToolsVersion ];
    abiVersions = [ imageAbi ];
    systemImageTypes = [ imageType ];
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
    inherit buildToolsVersion platformVersion;
    emulatorImage = "system-images;android-${platformVersion};${imageType};${imageAbi}";
  };
})
