# Temurin JDK base, pinned by digest (threat #48); Dependabot bumps tag and digest together.
FROM eclipse-temurin:25.0.5.1_2-jdk@sha256:eb239215d8ac266fa3bee3a79b24274dcfb53ce7e762d24d2147685435b1aaec

# Set working directory inside container
WORKDIR /app

# Copy the built jar from your local machine to the container
# Make sure you build your app first using `./mvnw clean package` or `./gradlew build`
COPY target/*.jar app.jar

# Expose the port your Spring Boot app listens on (default 8080)
EXPOSE 8080

# Run the jar file
ENTRYPOINT ["java","-jar","app.jar"]
