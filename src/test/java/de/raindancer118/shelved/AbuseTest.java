package de.raindancer118.shelved;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.annotation.DirtiesContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Limits that cost Tom mail reputation or money, over real HTTP: MockMvc skips the part of Tomcat that reads the proxy headers. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"shelved.auth-mode=accounts",
        "shelved.data-dir=target/test-data", "shelved.public-url=https://shelf.test", "shelved.mails-per-hour=3",
        "shelved.scans-per-hour=2"})
@Import({TestcontainersConfig.class, AbuseTest.Fakes.class})
@DirtiesContext
class AbuseTest {

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        FakeMailer fakeMailer() {
            return new FakeMailer();
        }

        @Bean
        @Primary
        FakeLibraryAi fakeAi() {
            return new FakeLibraryAi();
        }
    }

    static final String PASSWORD = "lang-genug-123";

    @LocalServerPort
    int port;
    @Autowired
    FakeMailer mail;

    @BeforeEach
    void clean() {
        mail.sent.clear();
    }

    /** One browser behind NPMplus, which appends the real address to whatever X-Forwarded-For the client sent. */
    class Browser {
        final HttpClient http = HttpClient.newHttpClient();
        final String address;
        String session = "";

        Browser(String address) {
            this.address = address;
        }

        HttpResponse<String> send(String method, String path, String body, String invented) throws Exception {
            return send(method, path, "application/json", HttpRequest.BodyPublishers.ofString(body), invented);
        }

        HttpResponse<String> send(String method, String path, String type, HttpRequest.BodyPublisher body, String invented) throws Exception {
            String token = UUID.randomUUID().toString();
            var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-For", invented == null ? address : invented + ", " + address)
                    .header("X-Forwarded-Proto", "https")
                    .header("Content-Type", type)
                    .header("Cookie", "XSRF-TOKEN=" + token + session).header("X-XSRF-TOKEN", token)
                    .method(method, body).build();
            var res = http.send(req, HttpResponse.BodyHandlers.ofString());
            res.headers().allValues("Set-Cookie").stream().filter(c -> c.startsWith("SESSION=") && !c.startsWith("SESSION=;"))
                    .findFirst().ifPresent(c -> session = "; " + c.substring(0, c.indexOf(';')));
            return res;
        }

        int register(String email, String invented) throws Exception {
            return send("POST", "/api/auth/register", """
                    {"email":"%s","name":"Test","password":"%s","libraryName":"Test"}""".formatted(email, PASSWORD), invented).statusCode();
        }

        int login(String email, String password, String invented) throws Exception {
            return send("POST", "/api/auth/login", """
                    {"email":"%s","password":"%s"}""".formatted(email, password), invented).statusCode();
        }

        Browser member(String email) throws Exception {
            assertThat(register(email, null)).isEqualTo(201);
            assertThat(send("POST", "/api/auth/verify", "{\"token\":\"" + mail.token(email) + "\"}", null).statusCode()).isEqualTo(200);
            assertThat(login(email, PASSWORD, null)).isEqualTo(200);
            return this;
        }

        int photo(String method, String path) throws Exception {
            var png = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(400, 600, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", png);
            var out = new java.io.ByteArrayOutputStream();
            out.writeBytes("--x\r\nContent-Disposition: form-data; name=\"image\"; filename=\"a.png\"\r\nContent-Type: image/png\r\n\r\n".getBytes());
            out.writeBytes(png.toByteArray());
            out.writeBytes("\r\n--x--\r\n".getBytes());
            return send(method, path, "multipart/form-data; boundary=x", HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()), null).statusCode();
        }
    }

    @Test
    void anInventedAddressDoesNotUnlockMoreRegistrationMails() throws Exception {
        Browser b = new Browser("203.0.113.1");
        for (int i = 0; i < 3; i++) {
            assertThat(b.register("opfer" + i + "@example.org", "198.51.100." + i)).isEqualTo(201);
        }
        assertThat(b.register("opfer9@example.org", "198.51.100.9")).isEqualTo(429);
        assertThat(mail.sent).hasSize(3);
        assertThat(new Browser("203.0.113.2").register("nachbar@example.org", null)).as("someone else is not affected").isEqualTo(201);
    }

    @Test
    void anInventedAddressDoesNotUnlockMorePasswordGuesses() throws Exception {
        Browser b = new Browser("203.0.113.3");
        for (int i = 0; i < 20; i++) {
            assertThat(b.login("konto" + i + "@example.org", "geraten-geraten", "198.51.100." + i)).isEqualTo(401);
        }
        assertThat(b.login("konto99@example.org", "geraten-geraten", "198.51.100.99")).isEqualTo(429);
    }

    /** Library names are free text, so invitations would otherwise carry any message to any mailbox. */
    @Test
    void aMemberCannotSendUnlimitedMails() throws Exception {
        Browser b = new Browser("203.0.113.4").member("spam@example.org");
        mail.sent.clear();
        int last = 201;
        for (int i = 0; i < 40 && last == 201; i++) {
            last = b.send("POST", "/api/library/invitations", "{\"email\":\"ziel" + i + "@example.org\"}", null).statusCode();
        }
        assertThat(last).isEqualTo(429);
        assertThat(mail.sent).hasSize(9);
        assertThat(b.send("POST", "/api/account/email", "{\"email\":\"neu@example.org\",\"password\":\"" + PASSWORD + "\"}", null).statusCode())
                .isEqualTo(429);
        assertThat(b.send("POST", "/api/account/export", "{}", null).statusCode()).isEqualTo(429);
    }

    /** Scans cost money, and anyone can open as many libraries as they like. */
    @Test
    void aSecondLibraryBringsNoSecondScanBudget() throws Exception {
        Browser b = new Browser("203.0.113.5").member("viele@example.org");
        assertThat(b.photo("POST", "/api/scans")).isEqualTo(202);
        assertThat(b.photo("POST", "/api/scans")).isEqualTo(202);
        assertThat(b.send("POST", "/api/libraries", "{\"name\":\"Noch eine\"}", null).statusCode()).isEqualTo(201);
        assertThat(b.photo("POST", "/api/scans")).isEqualTo(429);
    }

    @Test
    void photosOfSpineAndBackHaveABudgetToo() throws Exception {
        Browser b = new Browser("203.0.113.6").member("ruecken@example.org");
        String book = com.jayway.jsonpath.JsonPath.read(
                b.send("POST", "/api/books", "{\"title\":\"Momo\",\"authors\":[\"Michael Ende\"]}", null).body(), "$.id");
        for (int i = 0; i < 6; i++) {
            assertThat(b.photo("PUT", "/api/books/" + book + "/back")).isEqualTo(200);
        }
        assertThat(b.photo("PUT", "/api/books/" + book + "/back")).isEqualTo(429);
    }

    @Test
    void aNewPasswordEndsTheOtherSessions() throws Exception {
        Browser thief = new Browser("203.0.113.7").member("bestohlen@example.org");
        Browser owner = new Browser("203.0.113.8");
        assertThat(owner.login("bestohlen@example.org", PASSWORD, null)).isEqualTo(200);

        assertThat(owner.send("POST", "/api/account/password", "{\"current\":\"" + PASSWORD + "\",\"password\":\"neues-passwort-2\"}", null).statusCode())
                .isEqualTo(200);
        assertThat(thief.send("GET", "/api/account", "", null).statusCode()).isEqualTo(401);
        assertThat(owner.send("GET", "/api/account", "", null).statusCode()).as("the own session stays").isEqualTo(200);

        assertThat(owner.send("POST", "/api/auth/forgot", "{\"email\":\"bestohlen@example.org\"}", null).statusCode()).isEqualTo(204);
        assertThat(new Browser("203.0.113.9").send("POST", "/api/auth/reset", "{\"token\":\"" + mail.token("bestohlen@example.org")
                + "\",\"password\":\"neues-passwort-3\"}", null).statusCode()).isEqualTo(200);
        assertThat(owner.send("GET", "/api/account", "", null).statusCode()).isEqualTo(401);
    }

    /** bcrypt takes 72 bytes; more used to be answered in English, although the limit promised 200 characters. */
    @Test
    void tooLongPasswordsAreExplained() throws Exception {
        var res = new Browser("203.0.113.10").send("POST", "/api/auth/register", """
                {"email":"lang@example.org","name":"L","password":"%s","libraryName":"L"}""".formatted("ü".repeat(40)), null);
        assertThat(res.statusCode()).isEqualTo(400);
        assertThat(res.body()).contains("zu lang");
    }

    /** The portal login only works if the redirect address comes out as https. */
    @Test
    void theProxyStillDecidesAboutHttps() throws Exception {
        var res = new Browser("203.0.113.11").send("GET", "/index.html", "", null);
        assertThat(res.headers().firstValue("Strict-Transport-Security")).as("only sent on https requests").isPresent();
    }
}
