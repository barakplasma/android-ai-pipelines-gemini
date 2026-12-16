FROM eclipse-temurin:17-jdk-jammy
ARG HTTP_PROXY
ARG HTTPS_PROXY
ARG NO_PROXY
ENV ANDROID_HOME=/opt/android-sdk \
    ANDROID_SDK_ROOT=/opt/android-sdk \
    GRADLE_USER_HOME=/root/.gradle
RUN sed -i 's|http://|https://|g' /etc/apt/sources.list \
    && http_proxy="${HTTP_PROXY:-}" https_proxy="${HTTPS_PROXY:-}" no_proxy="${NO_PROXY:-}" apt-get update \
    && http_proxy="${HTTP_PROXY:-}" https_proxy="${HTTPS_PROXY:-}" no_proxy="${NO_PROXY:-}" apt-get install -y --no-install-recommends curl unzip ca-certificates python3 \
    libasound2 libdbus-1-3 libgl1 libnss3 libpulse0 libx11-6 libxcb1 libxcomposite1 libxcursor1 libxi6 libxrandr2 libxtst6 \
    && rm -rf /var/lib/apt/lists/*
# Pin the command line tools and verify Google's published archive bytes.
RUN curl -fsSL https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip -o /tmp/tools.zip \
    && echo '2d2d50857e4eb553af5a6dc3ad507a17adf43d115264b1afc116f95c92e5e258  /tmp/tools.zip' | sha256sum -c - \
    && mkdir -p /opt/android-sdk/cmdline-tools \
    && unzip -q /tmp/tools.zip -d /opt/android-sdk/cmdline-tools \
    && mv /opt/android-sdk/cmdline-tools/cmdline-tools /opt/android-sdk/cmdline-tools/latest \
    && rm /tmp/tools.zip
# Java SDK downloads happen in the Dagger graph after optional proxy configuration.
WORKDIR /src
