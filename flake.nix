{
  description = "Android-only dev environment for audiobookshelf-app";

  inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixpkgs-unstable";

  outputs = { self, nixpkgs }:
    let
      system = "x86_64-linux";

      # Optional: Android emulator + system image (unfree, needs KVM).
      withEmulator = false;

      pkgs = import nixpkgs {
        inherit system;
        config = {
          allowUnfree = true;
          android_sdk.accept_license = true;
        };
      };

      androidComposition = pkgs.androidenv.composeAndroidPackages {
        platformVersions = [ "36" ];
        buildToolsVersions = [ "35.0.0" ];
        includeEmulator = withEmulator;
        includeSystemImages = withEmulator;
        systemImageTypes = [ "google_apis" ];
        abiVersions = [ "x86_64" ];
      };
      androidsdk = androidComposition.androidsdk;
      sdkRoot = "${androidsdk}/libexec/android-sdk";
    in
    {
      devShells.${system}.default = pkgs.mkShell {
        packages = [
          pkgs.nodejs_22 # nodejs_20 was removed from nixpkgs (EOL); see plan
          pkgs.jdk21 # Capacitor 7 compiles with release 21 (CI uses 21 too)
          androidsdk
        ];

        JAVA_HOME = pkgs.jdk21.home;
        # app/build.gradle pins jvmToolchain(17): make JDK 17 discoverable
        GRADLE_OPTS = "-Dorg.gradle.java.installations.paths=${pkgs.jdk17.home}";
        ANDROID_HOME = sdkRoot;
        ANDROID_SDK_ROOT = sdkRoot;
        # Nuxt 2 / webpack 4 needs the legacy OpenSSL provider on Node >= 17
        NODE_OPTIONS = "--openssl-legacy-provider";

        shellHook = ''
          # Keep android/local.properties' sdk.dir pointing at the current SDK.
          __abs_root="$(git rev-parse --show-toplevel 2>/dev/null || echo "$PWD")"
          __props="$__abs_root/android/local.properties"
          if [ -d "$__abs_root/android" ]; then
            if [ -f "$__props" ]; then
              __new="$(grep -v '^sdk\.dir=' "$__props"; echo "sdk.dir=$ANDROID_HOME")"
            else
              __new="sdk.dir=$ANDROID_HOME"
            fi
            if [ ! -f "$__props" ] || [ "$__new" != "$(cat "$__props")" ]; then
              printf '%s\n' "$__new" > "$__props"
            fi
          fi
          unset __abs_root __props __new
        '';
      };

      apps.${system}.studio = {
        type = "app";
        program = "${pkgs.android-studio}/bin/android-studio";
      };
    };
}
