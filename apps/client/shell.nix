# Use `--arg c-toxcore PATH` to build with a local c-toxcore checkout.
{
  c-toxcore ? builtins.fetchGit {
    url = "https://github.com/TokTok/c-toxcore";
    rev = "844cd6156236b66ee65f0a3ecea46502b1d31474";
    submodules = true;
  },
}:
let
  android = import ((c-toxcore.outPath or c-toxcore) + "/other/android") { };
  inherit (android) pkgs;
in
android.shell {
  platformVersions = [ "37" ];
  buildToolsVersions = [
    "36.0.0"
    "37.0.0"
  ];
  jdk = pkgs.jdk21;
  packages = with pkgs; [
    cmake ninja nasm perl pkg-config gnumake curl git which file
    # For running the desktop app headless.
    xvfb-run xvfb openbox xdotool imagemagick fontconfig dejavu_fonts noto-fonts noto-fonts-color-emoji
  ];
  env = {
    # Prevent GTK file chooser aborts with GSettings schemas.
    XDG_DATA_DIRS = "${pkgs.gsettings-desktop-schemas}/share/gsettings-schemas/${pkgs.gsettings-desktop-schemas.name}:${pkgs.gtk3}/share/gsettings-schemas/${pkgs.gtk3.name}:${pkgs.hicolor-icon-theme}/share:${pkgs.adwaita-icon-theme}/share";
    # AWT, Skiko and GTK load these at run time.
    LD_LIBRARY_PATH = pkgs.lib.makeLibraryPath (with pkgs; [ libx11 libxext libxrender libxtst libxi libxrandr libGL fontconfig freetype gtk3 glib ]);
  };
}
