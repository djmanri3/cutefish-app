FROM debian:trixie-slim@sha256:353279db7fe205451ab3aaf24621c31ce51c344b72fc8a1e9e8003dc03833747

RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends ca-certificates \
    && rm -rf /var/lib/apt/lists/*

COPY cutefish.asc /etc/apt/keyrings/cutefish.asc
RUN echo 'deb [signed-by=/etc/apt/keyrings/cutefish.asc] https://download.cutefish.org/debian trixie-nightly main' \
      > /etc/apt/sources.list.d/cutefish.list \
    && apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
      gcc g++ pkg-config \
      cutefish-toolkit cutefish-framework cutefish-core \
      cutefish-calculator cutefish-filemanager cutefish-terminal \
      cutefish-settings cutefish-text-editor cutefish-system-monitor \
      cutefish-icon-theme cutefish-wallpapers \
      libwayland-dev libwayland-bin wayland-protocols \
      libseat-dev libdrm-dev libgbm-dev libegl-dev libgles-dev \
      libxkbcommon-dev libinput-dev libudev-dev libpam0g-dev \
      libpipewire-0.3-dev libspa-0.2-dev libsystemd-dev \
      libharfbuzz-dev libfreetype-dev libfontconfig-dev libicu-dev \
      libxcb1-dev libxcb-composite0-dev libxcb-xfixes0-dev \
      libxcb-shape0-dev libxcb-sync-dev \
      pipewire-bin pipewire-pulse wireplumber \
      libegl-mesa0 libgl1-mesa-dri \
    && rm -rf /var/lib/apt/lists/*
