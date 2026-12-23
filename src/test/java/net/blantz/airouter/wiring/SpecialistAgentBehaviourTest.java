/*
 * Copyright (C) 2026 Brian Lantz
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later
 * version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 * PARTICULAR PURPOSE. See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with
 * this program. If not, see <https://www.gnu.org/licenses/>.
 */
package net.blantz.airouter.wiring;

import static dev.langchain4j.test.LangChain4jAssertions.assertThat;
import static dev.langchain4j.test.service.AiServiceCapture.capture;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.util.concurrent.Futures;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points.ScoredPoint;
import io.qdrant.client.grpc.Points.SearchPoints;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.blantz.airouter.agents.CoderAgent;
import net.blantz.airouter.agents.Critic1Agent;
import net.blantz.airouter.agents.Critic2Agent;
import net.blantz.airouter.agents.FastAgent;
import net.blantz.airouter.agents.PlannerAgent;
import net.blantz.airouter.agents.RagAgent;
import net.blantz.airouter.classifier.FollowUp;
import net.blantz.airouter.config.QdrantConfig;
import net.blantz.airouter.config.RerankerConfig;
import net.blantz.airouter.config.RetrieverConfig;
import net.blantz.airouter.rag.RagSources;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * The six specialist agents {@link AgentBeans} builds, run on LangChain4j's scripted models
 * (langchain4j-test, Ai-router#36): what each sends its model. {@link StrongAgentBehaviourTest}
 * covers the seventh.
 */
class SpecialistAgentBehaviourTest {

  private final AgentBeans beans = new AgentBeans();

  private static ChatMemoryProvider memory() {
    return id -> MessageWindowChatMemory.builder().id(id).maxMessages(20).build();
  }

  /** Every message's text, in order, for checking what a request carried. */
  private static List<String> texts(final ChatRequest request) {
    return request.messages().stream().map(SpecialistAgentBehaviourTest::text).toList();
  }

  private static String text(final ChatMessage message) {
    return switch (message) {
      case dev.langchain4j.data.message.UserMessage u -> u.singleText();
      case dev.langchain4j.data.message.AiMessage a -> a.text();
      case dev.langchain4j.data.message.SystemMessage s -> s.text();
      default -> String.valueOf(message);
    };
  }

  /** Runs a token stream to its end and returns the text, failing on an error. */
  private static String streamed(final TokenStream stream) {
    final CompletableFuture<String> done = new CompletableFuture<>();
    stream
        .onPartialResponse(t -> {})
        .onCompleteResponse(r -> done.complete(r.aiMessage().text()))
        .onError(done::completeExceptionally)
        .start();
    return done.orTimeout(10, TimeUnit.SECONDS).join();
  }

  /** Only StrongAgent offers tools; the router handles tool use for the rest (Ai-router#34). */
  private static void offersNoTools(final List<ChatRequest> requests) {
    assertThat(requests).isNotEmpty().allSatisfy(r -> assertThat(r.toolSpecifications()).isEmpty());
  }

  private static void remembersThePreviousTurn(
      final List<ChatRequest> requests, final String firstQuestion, final String firstAnswer) {
    assertThat(requests).hasSize(2);
    assertThat(texts(requests.getFirst())).noneMatch(t -> t.contains(firstAnswer));
    assertThat(texts(requests.get(1))).contains(firstQuestion, firstAnswer);
  }

  @Nested
  @DisplayName("RagAgent")
  class Rag {

    private final QdrantClient qdrant = mock(QdrantClient.class);
    private final AllMiniLmL6V2EmbeddingModel embeddings = mock(AllMiniLmL6V2EmbeddingModel.class);

    /** The real RAG retriever, over a scripted Qdrant search. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private ContentRetriever retriever(final List<ScoredPoint> points) {
      when(embeddings.embed(anyString()))
          .thenReturn((Response) Response.from(Embedding.from(new float[] {0.1f, 0.2f, 0.3f})));
      when(qdrant.searchAsync(any(SearchPoints.class))).thenReturn(Futures.immediateFuture(points));
      final QdrantConfig config = new QdrantConfig();
      config.setCollection("documents");
      return new RagBeans(config, new RerankerConfig(), new RetrieverConfig(), null)
          .ragRetriever(qdrant, embeddings);
    }

    private static ScoredPoint chunk(final String text) {
      return ScoredPoint.newBuilder()
          .setScore(0.9f)
          .putPayload("text_segment", Value.newBuilder().setStringValue(text).build())
          .putPayload("source", Value.newBuilder().setStringValue("borg.md").build())
          .build();
    }

    private RagAgent agent(
        final MockChatModel model,
        final MockStreamingChatModel streaming,
        final ContentRetriever retriever) {
      return beans.ragAgent(model, streaming, memory(), retriever);
    }

    @Test
    @DisplayName("the retrieved chunk reaches the request and comes back as the answer's source")
    void retrievedChunkIsSentAndCited() {
      final MockChatModel model = MockChatModel.thatResponds("The Borg Queen leads the Borg.");
      final RagAgent agent =
          agent(
              model,
              MockStreamingChatModel.thatResponds("unused"),
              retriever(List.of(chunk("The Borg Queen coordinates the Collective."))));

      final AtomicReference<Result<String>> answer = new AtomicReference<>();
      final var capture =
          capture(
              () -> {
                answer.set(agent.answer("r1", "who leads the Borg?", new InvocationParameters()));
                return answer.get();
              });

      assertThat(capture)
          .hasRetrievedSourceContaining("coordinates the Collective")
          .hasOwnChatModelCallCount(1);
      assertThat(model.request())
          .hasSystemMessageContaining("using only the documents provided")
          .hasLastUserMessageContaining("who leads the Borg?")
          .hasLastUserMessageContaining("The Borg Queen coordinates the Collective.");
      assertThat(answer.get().sources())
          .singleElement()
          .satisfies(
              c ->
                  assertThat(c.textSegment().text())
                      .isEqualTo("The Borg Queen coordinates the Collective."));
      offersNoTools(model.requests());
    }

    @Test
    @DisplayName("the streamed answer's onRetrieved gives the same sources")
    void streamedAnswerReportsItsSources() {
      final MockStreamingChatModel streaming =
          MockStreamingChatModel.thatStreams("The Borg ", "Queen.");
      final RagAgent agent =
          agent(
              MockChatModel.thatResponds("unused"),
              streaming,
              retriever(List.of(chunk("The Borg Queen coordinates the Collective."))));

      final List<Content> retrieved = new ArrayList<>();
      final String text =
          streamed(
              agent
                  .answerStream("r2", "who leads the Borg?", new InvocationParameters())
                  .onRetrieved(retrieved::addAll));

      assertThat(text).isEqualTo("The Borg Queen.");
      assertThat(retrieved)
          .extracting(c -> c.textSegment().text())
          .containsExactly("The Borg Queen coordinates the Collective.");
      assertThat(streaming.request())
          .hasLastUserMessageContaining("The Borg Queen coordinates the Collective.");
      offersNoTools(streaming.requests());
    }

    @Test
    @DisplayName("with nothing retrieved the model is told no document matched")
    void nothingRetrieved() {
      final MockChatModel model = MockChatModel.thatResponds("It isn't in the documents.");
      final RagAgent agent =
          agent(model, MockStreamingChatModel.thatResponds("unused"), retriever(List.of()));

      agent.answer("r3", "who leads the Dominion?", new InvocationParameters());

      assertThat(model.request())
          .hasLastUserMessageContaining("who leads the Dominion?")
          .hasLastUserMessageContaining(RagSources.NO_MATCHING_DOCUMENTS);
    }

    @Test
    @DisplayName("the router's searchText is what the knowledge base is searched for")
    void searchTextIsWhatIsSearched() {
      final MockChatModel model = MockChatModel.thatResponds("Seven of Nine.");
      final RagAgent agent =
          agent(
              model,
              MockStreamingChatModel.thatResponds("unused"),
              retriever(List.of(chunk("Seven of Nine was a Borg drone."))));
      final InvocationParameters params = new InvocationParameters();
      params.put(FollowUp.SEARCH_TEXT, "which Borg drone joined Voyager? and her name?");

      agent.answer("r4", "and her name?", params);

      verify(embeddings).embed("which Borg drone joined Voyager? and her name?");
      assertThat(model.request()).hasLastUserMessageContaining("and her name?");
    }
  }

  @Nested
  @DisplayName("PlannerAgent")
  class Planner {

    private final List<String> asked = new ArrayList<>();

    /** Documents, then code, as {@link RagBeans#plannerRetriever} returns them. */
    private final ContentRetriever retriever =
        query -> {
          asked.add(query.text());
          return List.of(
              Content.from("ADR 7: caches live in the service layer."),
              Content.from("class OrderService { Order find(long id) { … } }"));
        };

    @Test
    @DisplayName("documents and code context arrive in the user message, searched by the task")
    void documentsAndCodeInTheUserMessage() {
      final MockChatModel model = MockChatModel.thatResponds("1. Add a cache.");
      final PlannerAgent agent =
          beans.plannerAgent(
              model, MockStreamingChatModel.thatResponds("unused"), memory(), retriever);

      assertThat(agent.plan("p1", "cache order lookups")).isEqualTo("1. Add a cache.");

      assertThat(asked).containsExactly("cache order lookups");
      assertThat(model.request())
          .hasSystemMessageContaining("senior software architect")
          .hasLastUserMessageContaining("cache order lookups")
          .hasLastUserMessageContaining("ADR 7: caches live in the service layer.")
          .hasLastUserMessageContaining("class OrderService");
      offersNoTools(model.requests());
    }

    @Test
    @DisplayName("the streamed plan gets the same context, and memory carries the previous turn")
    void streamedPlanRemembers() {
      final MockStreamingChatModel streaming =
          MockStreamingChatModel.thatResponds("1. Add a cache.").thenResponds("2. Expire it.");
      final PlannerAgent agent =
          beans.plannerAgent(MockChatModel.thatResponds("unused"), streaming, memory(), retriever);

      streamed(agent.planStream("p2", "cache order lookups"));
      streamed(agent.planStream("p2", "and expiry?"));

      assertThat(streaming.requests().getFirst())
          .hasLastUserMessageContaining("ADR 7: caches live in the service layer.");
      assertThat(streaming.lastRequest()).hasLastUserMessageContaining("and expiry?");
      assertThat(texts(streaming.lastRequest())).contains("1. Add a cache.");
      offersNoTools(streaming.requests());
    }
  }

  @Nested
  @DisplayName("CoderAgent")
  class Coder {

    @Test
    @DisplayName("matching code arrives in the user message, and memory carries the previous turn")
    void codeContextAndMemory() {
      final List<String> asked = new ArrayList<>();
      final MockStreamingChatModel streaming =
          MockStreamingChatModel.thatResponds("record Order(long id) {}")
              .thenResponds("record Order(long id, String note) {}");
      final CoderAgent agent =
          beans.coderAgent(
              streaming,
              memory(),
              query -> {
                asked.add(query.text());
                return List.of(Content.from("record Customer(long id) {}"));
              });

      assertThat(streamed(agent.code("c1", "write an Order record")))
          .isEqualTo("record Order(long id) {}");
      streamed(agent.code("c1", "add a note field"));

      assertThat(asked).containsExactly("write an Order record", "add a note field");
      assertThat(streaming.requests().getFirst())
          .hasSystemMessageContaining("expert Java developer")
          .hasLastUserMessageContaining("write an Order record")
          .hasLastUserMessageContaining("record Customer(long id) {}");
      assertThat(texts(streaming.lastRequest())).contains("record Order(long id) {}");
      offersNoTools(streaming.requests());
    }
  }

  @Nested
  @DisplayName("Critic1Agent")
  class Critic1 {

    @Test
    @DisplayName("reviews for correctness and remembers its previous review")
    void reviewsAndRemembers() {
      final MockChatModel model =
          MockChatModel.thatResponds("major: null id").thenResponds("minor: naming");
      final Critic1Agent agent =
          beans.critic1Agent(model, MockStreamingChatModel.thatResponds("unused"), memory());

      agent.reviewBlocking("k1", "Order find(Long id) { return repo.get(id); }");
      agent.reviewBlocking("k1", "and now?");

      assertThat(model.requests().getFirst()).hasSystemMessageContaining("focused on correctness");
      remembersThePreviousTurn(
          model.requests(), "Order find(Long id) { return repo.get(id); }", "major: null id");
      offersNoTools(model.requests());
    }

    @Test
    @DisplayName("the streamed review, the fact check and the correction each use their own prompt")
    void ownSystemMessages() {
      final MockStreamingChatModel streaming = MockStreamingChatModel.thatResponds("minor: x");
      final MockChatModel model = MockChatModel.thatResponds("VERIFIED").thenResponds("Fixed.");
      final Critic1Agent agent = beans.critic1Agent(model, streaming, memory());

      streamed(agent.review("k2", "int x;"));
      assertThat(agent.verify("k3", "Is Java 21 an LTS release?")).isEqualTo("VERIFIED");
      agent.correct("k4", "fix the flagged claims");

      assertThat(streaming.request()).hasSystemMessageContaining("focused on correctness");
      assertThat(model.requests().getFirst())
          .hasSystemMessageContaining("critical fact-checker")
          .hasLastUserMessageContaining("Is Java 21 an LTS release?");
      assertThat(model.lastRequest()).hasSystemMessageContaining("response editor");
      offersNoTools(streaming.requests());
      offersNoTools(model.requests());
    }
  }

  @Nested
  @DisplayName("Critic2Agent")
  class Critic2 {

    @Test
    @DisplayName("reviews for design and remembers its previous review, streamed or not")
    void reviewsAndRemembers() {
      final MockChatModel model = MockChatModel.thatResponds("major: god class");
      final MockStreamingChatModel streaming =
          MockStreamingChatModel.thatResponds("minor: split it");
      final Critic2Agent agent = beans.critic2Agent(model, streaming, memory());

      agent.reviewBlocking("d1", "class Everything {}");
      streamed(agent.review("d1", "and the tests?"));

      assertThat(model.request())
          .hasSystemMessageContaining("focused on design quality")
          .hasLastUserMessageContaining("class Everything {}");
      assertThat(texts(streaming.request())).contains("class Everything {}", "major: god class");
      assertThat(streaming.request()).hasLastUserMessageContaining("and the tests?");
      offersNoTools(model.requests());
      offersNoTools(streaming.requests());
    }
  }

  @Nested
  @DisplayName("FastAgent")
  class Fast {

    @Test
    @DisplayName("answers as a general assistant and remembers the previous turn")
    void chatRemembers() {
      final MockChatModel model =
          MockChatModel.thatResponds("Picard.").thenResponds("The Enterprise-D.");
      final FastAgent agent = beans.fastAgent(model, memory());

      agent.chat("f1", "who captains the Enterprise-D?");
      assertThat(agent.chat("f1", "and his ship?")).isEqualTo("The Enterprise-D.");

      assertThat(model.requests().getFirst())
          .hasSystemMessageContaining("general-purpose assistant");
      remembersThePreviousTurn(model.requests(), "who captains the Enterprise-D?", "Picard.");
      offersNoTools(model.requests());
    }

    @Test
    @DisplayName("classify sends the prompt inside the category template")
    void classify() {
      final MockChatModel model = MockChatModel.thatResponds("code");
      final FastAgent agent = beans.fastAgent(model, memory());

      assertThat(agent.classify("refactor this loop")).isEqualTo("code");

      assertThat(model.request())
          .hasLastUserMessageContaining("Classify the following prompt")
          .hasLastUserMessageContaining("Prompt: refactor this loop");
      offersNoTools(model.requests());
    }
  }
}
