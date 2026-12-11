{
  lib,
  stdenvNoCC,
  gradle_8,
  jdk17,
  androidenv,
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
  version = "0.1.0";
  src = lib.fileset.toSource {
    root = ../../..;
    fileset = lib.fileset.unions [
      ../../../app/build.gradle
      ../../../app/src
      ../../../settings.gradle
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
        signingConfigs.debug.storeFile = file(System.getenv('SCIPNET_DEBUG_KEYSTORE'))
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
  gradleBuildTask = ":app:assembleDebug";
  gradleUpdateTask = ":app:assembleDebug";
  gradleFlags = [ "--max-workers=2" ];
  preBuild = ''
    export HOME="$TMPDIR/home"
    mkdir -p "$HOME/.android"
    # Public, development-only signing identity: do not generate random keys in
    # the sandbox, or otherwise identical builds produce different APKs.
    base64 -d ${./debug.keystore.base64} > "$HOME/.android/debug.keystore"
    export SCIPNET_DEBUG_KEYSTORE="$HOME/.android/debug.keystore"
  '';
  installPhase = ''
    runHook preInstall
    install -Dm444 app/build/outputs/apk/debug/app-debug.apk "$out/scipnet-reader.apk"
    runHook postInstall
  '';
  dontFixup = true;
  meta = {
    description = "SCiPNET Reader signed Android debug APK";
    platforms = [ "x86_64-linux" ];
  };
})
