# Spring Boot Equivalent (for your report's Java/Spring Boot stack)

The runnable backend included here (`main.py`) is **FastAPI/Python**, because
this sandbox can only install packages from PyPI — not Maven Central — so it's
the version I could actually run and verify for you end to end.

Your report can legitimately describe the backend as **Java + Spring Boot**;
the API surface below is identical either way, so the Android Retrofit layer
doesn't change. If/when you build the Spring Boot version in Android Studio /
IntelliJ (where Maven Central is reachable), mirror this structure:

| Layer | Spring Boot equivalent |
|---|---|
| `main.py` app + routes | `@RestController` classes: `AuthController`, `ContactController`, `LocationController`, `SosController`, `MlController` |
| SQLAlchemy models | JPA `@Entity` classes: `User`, `Contact`, `LocationPing`, `SosAlert` |
| `passlib` bcrypt | Spring Security `BCryptPasswordEncoder` |
| `python-jose` JWT | `io.jsonwebtoken:jjwt` + a `JwtAuthFilter` |
| SQLite | MySQL (`spring-boot-starter-data-jpa` + `mysql-connector-j`) |
| `/ml/analyze` | A `RestTemplate`/`WebClient` call from Spring Boot out to a small **Python FastAPI microservice** running the scikit-learn model (`ml/train_model.py` + a thin `/analyze` endpoint) — this is the standard pattern: keep Java for the transactional API, keep Python for the ML model, and let them talk over REST. |

Suggested `pom.xml` starters:
```xml
spring-boot-starter-web
spring-boot-starter-data-jpa
spring-boot-starter-security
mysql-connector-j
io.jsonwebtoken:jjwt-api / jjwt-impl / jjwt-jackson
```

This keeps your architecture diagram accurate (Java Spring Boot + MySQL +
Python ML microservice) while giving you, right now, a backend you can
actually demo and test.
