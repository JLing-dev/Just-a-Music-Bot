FROM eclipse-temurin:25-jre

RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg curl ca-certificates unzip \
 && rm -rf /var/lib/apt/lists/*

RUN curl -fsSL https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp_linux -o /usr/local/bin/yt-dlp \
 && chmod a+rx /usr/local/bin/yt-dlp

RUN curl -fsSL https://github.com/denoland/deno/releases/latest/download/deno-x86_64-unknown-linux-gnu.zip -o /tmp/deno.zip \
 && unzip /tmp/deno.zip -d /usr/local/bin && rm /tmp/deno.zip && chmod a+rx /usr/local/bin/deno

WORKDIR /app
COPY lib /app/lib

ENTRYPOINT ["sh", "-c", "yt-dlp -U || true; exec java --enable-native-access=ALL-UNNAMED -cp '/app/lib/*' Main"]