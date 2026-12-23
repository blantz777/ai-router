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
package net.blantz.airouter.rag;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.rag.query.Metadata;
import dev.langchain4j.rag.query.Query;
import java.util.List;
import net.blantz.airouter.classifier.FollowUp;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class QdrantDirectRetrieverSkipTest {

  private static Query query(final InvocationParameters params) {
    final InvocationContext ctx = InvocationContext.builder().invocationParameters(params).build();
    return Query.from(
        "What is JPA",
        new Metadata.Builder()
            .chatMessage(UserMessage.from("What is JPA"))
            .chatMemory(List.of())
            .invocationContext(ctx)
            .build());
  }

  @Test
  @DisplayName("a call marked as already searched is skipped; an unmarked one isn't")
  void alreadySearched() {
    final InvocationParameters marked = new InvocationParameters();
    marked.put(FollowUp.NO_RETRIEVAL, Boolean.TRUE);
    assertTrue(QdrantDirectRetriever.alreadySearched(query(marked)));
    assertFalse(QdrantDirectRetriever.alreadySearched(query(new InvocationParameters())));
    assertFalse(QdrantDirectRetriever.alreadySearched(Query.from("q")));
  }

  @Test
  @DisplayName("the router's search text wins over the prompt the agent saw")
  void routedSearchText() {
    final InvocationParameters params = new InvocationParameters();
    params.put(FollowUp.SEARCH_TEXT, "What is JPA");
    final InvocationContext ctx = InvocationContext.builder().invocationParameters(params).build();
    final Query withSkill =
        Query.from(
            "Skill: answer briefly.\n\nWhat is JPA",
            new Metadata.Builder()
                .chatMessage(UserMessage.from("What is JPA"))
                .chatMemory(List.of())
                .invocationContext(ctx)
                .build());
    assertEquals("What is JPA", QdrantDirectRetriever.searchText(withSkill));
  }

  @Test
  @DisplayName("a date limit the router passed is read; anything else is no limit")
  void publishedSince() {
    final java.time.Instant since = java.time.Instant.parse("2026-11-23T00:00:00Z");
    final InvocationParameters params = new InvocationParameters();
    params.put(FollowUp.PUBLISHED_SINCE, since);
    final InvocationParameters wrong = new InvocationParameters();
    wrong.put(FollowUp.PUBLISHED_SINCE, "2026-11-23");
    assertEquals(since, QdrantDirectRetriever.publishedSince(query(params)));
    assertNull(QdrantDirectRetriever.publishedSince(query(wrong)));
    assertNull(QdrantDirectRetriever.publishedSince(Query.from("q")));
  }
}
