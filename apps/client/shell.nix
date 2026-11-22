# The tools to build kTox on NixOS.
let
  nixpkgs = builtins.fetchTarball {
    url = "https://github.com/NixOS/nixpkgs/archive/9fbb54b33e91ee4ca368e35a78e0613c720600b3.tar.gz";
    sha256 = "sha256:0q7588a893rijgzwpcba5q72cjzmha4pgi6aaghipp2aj8872pki";
  };
  pkgs = import nixpkgs {
    system = "x86_64-linux";
    config = {
      allowUnfree = true;
      android_sdk.accept_license = true;
    };
  };
  android = pkgs.androidenv.composeAndroidPackages {
    platformVersions = [ "37" ];
    buildToolsVersions = [ "36.0.0" "37.0.0" ];
    includeNDK = true;
    ndkVersions = [ "27.0.12077973" ];
  };
  sdk = "${android.androidsdk}/libexec/android-sdk";
in
pkgs.mkShell {
  packages = with pkgs; [
    android.androidsdk jdk21 cmake ninja nasm perl pkg-config gnumake curl git which file
    # Running the desktop app headless.
    xvfb-run xvfb openbox xdotool imagemagick fontconfig dejavu_fonts noto-fonts noto-fonts-color-emoji
  ];
  ANDROID_HOME = sdk;
  ANDROID_SDK_ROOT = sdk;
  ANDROID_NDK_HOME = "${sdk}/ndk/27.0.12077973";
  JAVA_HOME = pkgs.jdk21.home;
  # Gradle's own aapt2 is a generic Linux binary that NixOS can't run.
  GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${sdk}/build-tools/37.0.0/aapt2";
  # GTK's file chooser aborts without GSettings schemas.
  XDG_DATA_DIRS = "${pkgs.gsettings-desktop-schemas}/share/gsettings-schemas/${pkgs.gsettings-desktop-schemas.name}:${pkgs.gtk3}/share/gsettings-schemas/${pkgs.gtk3.name}:${pkgs.hicolor-icon-theme}/share:${pkgs.adwaita-icon-theme}/share";
  # AWT finds X and fonts through these.
  LD_LIBRARY_PATH = pkgs.lib.makeLibraryPath (with pkgs; [ libx11 libxext libxrender libxtst libxi libxrandr libGL fontconfig freetype gtk3 glib ]);
}
