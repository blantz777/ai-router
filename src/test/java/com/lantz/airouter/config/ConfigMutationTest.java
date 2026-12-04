package com.lantz.airouter.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lantz.airouter.feedback.RequestTrace;
import com.lantz.airouter.utils.ClusterMcpTools;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistration;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;

/** Plain unit tests pinning details of the small config classes. */
@DisplayName("config details")
class ConfigMutationTest {

  @Nested
  @DisplayName("EvalsWebConfig")
  class Evals {

    private String location(final String dir) {
      final ResourceHandlerRegistry registry = mock(ResourceHandlerRegistry.class);
      final ResourceHandlerRegistration registration = mock(ResourceHandlerRegistration.class);
      when(registry.addResourceHandler(any(String[].class))).thenReturn(registration);
      when(registration.addResourceLocations(any(String[].class))).thenReturn(registration);
      new EvalsWebConfig(dir).addResourceHandlers(registry);
      final org.mockito.ArgumentCaptor<String> captor =
          org.mockito.ArgumentCaptor.forClass(String.class);
      verify(registration).addResourceLocations(captor.capture());
      return captor.getValue();
    }

    @Test
    @DisplayName("the folder gets exactly one trailing slash")
    void oneSlash() {
      assertEquals("file:/tmp/report/", location("/tmp/report"));
      assertEquals("file:/tmp/report/", location("/tmp/report/"));
    }
  }

  @Nested
  @DisplayName("SpockWebConfig")
  class Spock {

    /** Exposes the registered CORS configurations. */
    private static final class Cors extends CorsRegistry {
      Map<String, CorsConfiguration> configs() {
        return getCorsConfigurations();
      }
    }

    /** Exposes the registered interceptors. */
    private static final class Interceptors extends InterceptorRegistry {
      List<Object> all() {
        return getInterceptors();
      }
    }

    @Test
    @DisplayName("a blank public URL adds no origin; a null URL is blank")
    void origins() {
      final Cors cors = new Cors();
      new SpockWebConfig("http://spock:8083/ ", null).addCorsMappings(cors);
      assertEquals(List.of("http://spock:8083"), cors.configs().get("/v1/**").getAllowedOrigins());
      final Cors both = new Cors();
      new SpockWebConfig("http://spock:8083", "https://nas:8443//").addCorsMappings(both);
      assertEquals(
          List.of("http://spock:8083", "https://nas:8443"),
          both.configs().get("/v1/**").getAllowedOrigins());
    }

    @Test
    @DisplayName("the /v1 interceptor turns proxy buffering off and lets the request through")
    void interceptor() throws Exception {
      final Interceptors registry = new Interceptors();
      new SpockWebConfig("http://spock:8083", "").addInterceptors(registry);
      final HandlerInterceptor interceptor = (HandlerInterceptor) registry.all().get(0);
      final MockHttpServletResponse response = new MockHttpServletResponse();
      assertTrue(
          interceptor.preHandle(
              new MockHttpServletRequest("POST", "/v1/chat/completions"), response, new Object()));
      assertEquals("no", response.getHeader("X-Accel-Buffering"));
    }
  }

  @Nested
  @DisplayName("RequestLoggingFilter")
  class RequestLogging {

    private String logged(final byte[] body) throws Exception {
      final MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/messages");
      request.setContent(body);
      try (LogCapture log = new LogCapture(RequestLoggingFilter.class)) {
        new RequestLoggingFilter(true)
            .doFilter(
                request,
                new MockHttpServletResponse(),
                (req, res) -> req.getInputStream().readAllBytes());
        return log.lines().get(0);
      }
    }

    @Test
    @DisplayName("the body is logged as read, a blank one as (empty)")
    void body() throws Exception {
      assertEquals(
          "REQUEST POST /v1/messages | body={\"a\":1}",
          logged("{\"a\":1}".getBytes(StandardCharsets.UTF_8)));
      assertEquals(
          "REQUEST POST /v1/messages | body=(empty)", logged(" ".getBytes(StandardCharsets.UTF_8)));
      assertEquals("REQUEST POST /v1/messages | body=(empty)", logged(new byte[0]));
    }
  }

  @Nested
  @DisplayName("ThisHost")
  class Host {

    @Test
    @DisplayName("a host name is no IP literal, even one that resolves without the network")
    void namesAreNoLiterals() {
      assertNull(ThisHost.literal("localhost"));
      assertNotNull(ThisHost.literal("127.0.0.1"));
    }

    @Test
    @DisplayName("one of this machine's own non-loopback addresses is this host")
    void ownAddress() throws Exception {
      String own = null;
      for (final NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
        for (final InetAddress a : Collections.list(nic.getInetAddresses())) {
          if (a instanceof Inet4Address && !a.isLoopbackAddress()) own = a.getHostAddress();
        }
      }
      Assumptions.assumeTrue(own != null, "no non-loopback IPv4 address");
      assertTrue(ThisHost.is(own));
    }
  }

  @Nested
  @DisplayName("RequestTokens")
  class Tokens {

    @SuppressWarnings("unchecked")
    private ThreadLocal<Integer[]> current() {
      return (ThreadLocal<Integer[]>) ReflectionTestUtils.getField(RequestTokens.class, "CURRENT");
    }

    @Test
    @DisplayName(
        "a count leaves nothing behind on its thread; after a nested one, the outer adds up")
    void restores() throws Exception {
      final AtomicReference<Object> failure = new AtomicReference<>();
      final Thread t =
          Thread.ofPlatform()
              .start(
                  () -> {
                    try {
                      RequestTokens.add(1, 1); // nothing is being counted: ignored
                      final RequestTokens.Counted<String> outer =
                          RequestTokens.count(
                              () -> {
                                RequestTokens.count(() -> 1);
                                RequestTokens.add(100, 7);
                                return "x";
                              });
                      assertEquals(100, outer.inputTokens());
                      assertEquals(7, outer.outputTokens());
                      assertNull(current().get());
                    } catch (Throwable e) {
                      failure.set(e);
                    }
                  });
      t.join();
      assertNull(failure.get());
    }
  }

  @Nested
  @DisplayName("TokenUsageMetrics")
  class Usage {

    private ChatModelResponseContext context(final String requestModel, final TokenUsage usage) {
      final ChatResponse.Builder response = ChatResponse.builder().aiMessage(AiMessage.from("ok"));
      if (usage != null) response.tokenUsage(usage);
      return new ChatModelResponseContext(
          response.build(),
          ChatRequest.builder().messages(UserMessage.from("hi")).modelName(requestModel).build(),
          ModelProvider.OLLAMA,
          Map.of());
    }

    @Test
    @DisplayName("no counter is made for zero tokens")
    void zeroIsNotCounted() {
      final SimpleMeterRegistry registry = new SimpleMeterRegistry();
      Metrics.addRegistry(registry);
      try {
        TokenUsageMetrics.INSTANCE.onResponse(context("zero-model", new TokenUsage(0, 3)));
        assertNull(
            registry
                .find("airouter.tokens")
                .tag("model", "zero-model")
                .tag("kind", "prompt")
                .counter());
        assertEquals(
            3.0,
            registry
                .find("airouter.tokens")
                .tag("model", "zero-model")
                .tag("kind", "completion")
                .counter()
                .count());
      } finally {
        Metrics.removeRegistry(registry);
      }
    }

    @Test
    @DisplayName("the request's model is traced when the response names none")
    void tracesTheRequestsModel() {
      RequestTrace.during(
          "tokens-model",
          "s",
          "OPENAI",
          "auto",
          () -> TokenUsageMetrics.INSTANCE.onResponse(context("gpt-oss:120b", null)));
      assertEquals(
          List.of("gpt-oss:120b"), RequestTrace.find("tokens-model").orElseThrow().models());
    }
  }

  @Nested
  @DisplayName("TomcatDirectoriesConfig")
  class Tomcat {

    @TempDir Path tmp;

    @Test
    @DisplayName("counts the directories removed, skips files, and logs only when it removed some")
    void counts() throws Exception {
      Files.createDirectories(tmp.resolve("tomcat.8080.1/work"));
      Files.createDirectory(tmp.resolve("tomcat.8080.2"));
      final Path file = Files.createFile(tmp.resolve("tomcat.8080.file"));
      try (LogCapture log = new LogCapture(TomcatDirectoriesConfig.class)) {
        assertEquals(2, TomcatDirectoriesConfig.deleteLeftovers(tmp, "tomcat.8080.*"));
        assertTrue(Files.exists(file));
        assertEquals(1, log.lines().size());
        assertEquals(0, TomcatDirectoriesConfig.deleteLeftovers(tmp, "tomcat.9999.*"));
        assertEquals(1, log.lines().size());
      }
      Files.createDirectory(tmp.resolve("tomcat.8081.1"));
      assertEquals(1, TomcatDirectoriesConfig.deleteLeftovers(tmp, "tomcat.8081.*"));
    }
  }

  @Nested
  @DisplayName("ToolConfig")
  class Tools {

    @Test
    @DisplayName("the disabled names are the ones set")
    void disabledNames() {
      final ToolConfig config = new ToolConfig();
      config.setDisabledNames(new ArrayList<>(List.of("generate_image")));
      assertEquals(List.of("generate_image"), config.getDisabledNames());
    }
  }

  @Nested
  @DisplayName("ListToolsRunner")
  class ListTools {

    @Test
    @DisplayName("each source's tools end with a blank line")
    void layout() {
      final ClusterMcpTools tools = mock(ClusterMcpTools.class);
      when(tools.toolDefinitions())
          .thenReturn(
              List.of(
                  com.lantz.mcp.api.ToolDefinition.of(
                      "t", "d", List.of(), s -> true, (args, key) -> null, "src")));
      final ByteArrayOutputStream captured = new ByteArrayOutputStream();
      new ListToolsRunner(
          tools,
          mock(ApplicationContext.class),
          new PrintStream(captured, false, StandardCharsets.UTF_8)) {
        @Override
        protected void exit() {}
      }.run(new String[0]);
      final String nl = System.lineSeparator();
      assertEquals(
          "Source: src" + nl + String.format("    %-30s [%-4s]%n  %s%n%n", "t", "MCP", "d") + nl,
          captured.toString(StandardCharsets.UTF_8));
    }
  }
}
