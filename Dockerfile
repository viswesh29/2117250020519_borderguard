FROM maven:3.9.6-eclipse-temurin-17 AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN mvn clean package -DskipTests

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /app/target/*.jar app.jar
RUN mkdir -p alerts_photos
EXPOSE 8080
ENTRYPOINT ["sh", "-c", "java -Xmx300m -Dserver.port=${PORT:-8080} -jar app.jar"]
