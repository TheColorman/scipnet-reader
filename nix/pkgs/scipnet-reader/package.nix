{
  lib,
  stdenvNoCC,
  gradle_8,
  jdk17,
  androidenv,
  release ? false,
}:
let
  sdk =
    (androidenv.composeAndroidPackages {
      platformVersions = [ "35" ];
      buildToolsVersions = [ "35.0.0" ];
      includeEmulator = false;
      includeSystemImages = false;
      includeCmake = false;
      toolsVersion = null;
    }).androidsdk;
  sdkRoot = "${sdk}/libexec/android-sdk";
in
stdenvNoCC.mkDerivation (finalAttrs: {
  pname = "scipnet-reader";
  version = "0.2.0-rc.1";
  src = lib.fileset.toSource {
    root = ../../..;
    fileset = lib.fileset.unions [
      ../../../app/build.gradle
      ../../../app/src
      ../../../settings.gradle
      ../../../gradle.properties
    ];
  };
  nativeBuildInputs = [
    gradle_8
    jdk17
  ];
  JAVA_HOME = jdk17.home;
  ANDROID_HOME = sdkRoot;
  ANDROID_SDK_ROOT = sdkRoot;
  GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${sdkRoot}/build-tools/35.0.0/aapt2";

  postPatch = ''
    # AGP otherwise embeds randomly encrypted dependency metadata in the APK
    # signing block, making identical builds differ despite identical ZIP files.
    cat >> app/build.gradle <<'EOF'
    android {
        ${lib.optionalString (!release) "signingConfigs.debug.storeFile = file(System.getenv('SCIPNET_DEBUG_KEYSTORE'))"}
        dependenciesInfo {
            includeInApk = false
            includeInBundle = false
        }
    }
    EOF
  '';
  mitmCache = gradle_8.fetchDeps {
    pkg = finalAttrs.finalPackage;
    data = ./deps.json;
  };
  passthru.buildSdk = sdk;
  gradleBuildTask = if release then ":app:assembleRelease" else ":app:assembleDebug";
  gradleUpdateTask = if release then ":app:assembleRelease" else ":app:assembleDebug";
  # The pinned offline dependency cache does not contain AGP's release lint.
  gradleFlags = [ "--max-workers=2" ] ++ lib.optionals release [ "-x" "lintVitalRelease" ];
  preBuild = ''
    export HOME="$TMPDIR/home"
    mkdir -p "$HOME/.android"
    ${lib.optionalString (!release) ''
      # Public development-only signing identity, for reproducible debug APKs.
      base64 -d ${./debug.keystore.base64} > "$HOME/.android/debug.keystore"
      export SCIPNET_DEBUG_KEYSTORE="$HOME/.android/debug.keystore"
    ''}
  '';
  installPhase = ''
    runHook preInstall
    install -Dm444 app/build/outputs/apk/${if release then "release/app-release-unsigned.apk" else "debug/app-debug.apk"} "$out/scipnet-reader.apk"
    runHook postInstall
  '';
  dontFixup = true;
  meta = {
    description = if release then "SCiPNET Reader unsigned Android release APK" else "SCiPNET Reader signed Android debug APK";
    platforms = [ "x86_64-linux" ];
  };
})
