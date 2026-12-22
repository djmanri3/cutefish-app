FROM debian:trixie-slim@sha256:353279db7fe205451ab3aaf24621c31ce51c344b72fc8a1e9e8003dc03833747

RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        chromium openssh-client openssh-server sudo \
    && useradd --create-home --uid 1000 --shell /bin/bash cutefish \
    && usermod --append --groups sudo cutefish \
    && printf 'cutefish ALL=(ALL:ALL) NOPASSWD:ALL\n' > /etc/sudoers.d/cutefish \
    && chmod 0440 /etc/sudoers.d/cutefish \
    && visudo --check \
    && rm -f /etc/ssh/ssh_host_* \
    && apt-get clean \
    && rm -rf /var/lib/apt/lists/*
