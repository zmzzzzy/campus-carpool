# 构建阶段：编译 Java
FROM eclipse-temurin:17-jdk AS build
WORKDIR /app
COPY src ./src
COPY web ./web
COPY lib ./lib
RUN javac -encoding UTF-8 -cp "lib/sqlite-jdbc.jar:lib/gson.jar" -d out src/Main.java

# 运行阶段：只要 JRE
FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /app/out ./out
COPY --from=build /app/web ./web
COPY --from=build /app/lib ./lib

# Render / Railway 等平台会注入 PORT，程序里读它
ENV PORT=8080
EXPOSE 8080
CMD ["sh", "-c", "java -cp 'out:lib/sqlite-jdbc.jar:lib/gson.jar' Main web"]
