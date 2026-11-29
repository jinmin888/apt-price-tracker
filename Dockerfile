# 웹 관리 화면(web 프로필)을 컨테이너로 띄운다.
# 네이버 조회는 헤드풀 브라우저가 필요하므로 Playwright 이미지(Chromium + Xvfb)를 쓴다.
# Google Chrome은 linux/arm64 빌드가 없어서 Playwright Chromium(channel: chromium)을 쓴다.

# ---- 1) jar 빌드 ----
FROM eclipse-temurin:17-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
RUN ./gradlew --no-daemon dependencies > /dev/null
COPY src src
RUN ./gradlew --no-daemon bootJar -x test && cp build/libs/*[!n].jar /app.jar

# ---- 2) 실행 이미지 ----
# 태그는 package-lock.json의 playwright-core 버전과 맞춘다(브라우저 리비전이 일치해야 함).
FROM mcr.microsoft.com/playwright:v1.61.1-noble
RUN apt-get update \
 && apt-get install -y --no-install-recommends openjdk-17-jre-headless fonts-noto-cjk tzdata \
 && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci --omit=dev
COPY scripts/naver-browser-fetch.js scripts/
COPY --from=build /app.jar app.jar
COPY docker/entrypoint.sh /entrypoint.sh
RUN chmod +x /entrypoint.sh

ENV TZ=Asia/Seoul \
    NAVER_BROWSER_CHANNEL=chromium \
    SPRING_PROFILES_ACTIVE=web \
    SERVER_ADDRESS=0.0.0.0 \
    JAVA_TOOL_OPTIONS="-Dfile.encoding=UTF-8 -Dsun.jnu.encoding=UTF-8"
EXPOSE 8090
VOLUME /app/data
ENTRYPOINT ["/entrypoint.sh"]
