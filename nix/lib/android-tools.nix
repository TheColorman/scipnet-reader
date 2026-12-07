{ pkgs, sdk }:
let
  sdkRoot = "${sdk}/libexec/android-sdk";
in
{
  packages = [
    pkgs.jdk17
    # Use the Gradle CLI without nixpkgs' offline build hooks.
    pkgs.gradle_8.unwrapped
    sdk
  ];

  env = {
    JAVA_HOME = pkgs.jdk17.home;
    ANDROID_HOME = sdkRoot;
    ANDROID_SDK_ROOT = sdkRoot;
    # Use the Nix-patched binary instead of the one Gradle downloads from Maven.
    GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${sdkRoot}/build-tools/${sdk.buildToolsVersion}/aapt2";
  };
}
