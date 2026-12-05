# Temurin JDK base, pinned by digest (threat #48); Dependabot bumps tag and digest together.
FROM eclipse-temurin:27.0.1.0-jdk@sha256:5e6d9093c7a8e95adfaa8828253c58f2c6820116d07a062440a778358807578a

# Set working directory inside container
WORKDIR /app

# Copy the built jar from your local machine to the container
# Make sure you build your app first using `./mvnw clean package` or `./gradlew build`
COPY target/*.jar app.jar

# Expose the port your Spring Boot app listens on (default 8080)
EXPOSE 8080

# Run the jar file
ENTRYPOINT ["java","-jar","app.jar"]
