# rk3229-caster server: AirPlay in, box-friendly MPEG-TS out
FROM ubuntu:24.04
ENV DEBIAN_FRONTEND=noninteractive
RUN apt-get update && apt-get install -y --no-install-recommends \
      git ca-certificates cmake build-essential pkg-config curl \
      libssl-dev libplist-dev libgstreamer1.0-dev libgstreamer-plugins-base1.0-dev \
      gstreamer1.0-tools gstreamer1.0-plugins-base gstreamer1.0-plugins-good \
      gstreamer1.0-plugins-bad gstreamer1.0-plugins-ugly gstreamer1.0-libav \
    && rm -rf /var/lib/apt/lists/*
# UxPlay >= 1.74 has built-in mDNS (no avahi/dbus needed inside the container)
RUN git clone --depth 1 https://github.com/FDH2/UxPlay.git /src/uxplay \
 && cmake -S /src/uxplay -B /src/uxplay/build -DNO_MARCH_NATIVE=ON \
 && make -C /src/uxplay/build -j"$(nproc)" && make -C /src/uxplay/build install
COPY run.sh /run.sh
RUN chmod +x /run.sh
CMD ["/run.sh"]
