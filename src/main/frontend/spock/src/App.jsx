import React from 'react';
import { marked } from 'marked';
import DOMPurify from 'dompurify';
import hljs from 'highlight.js';
import {
  PRESETS,
  DEFAULT_SETTINGS,
  SUGGESTIONS,
  formatDuration,
  formatUsage,
} from './providers.js';

marked.setOptions({ breaks: true, gfm: true });

const MOBILE_BREAKPOINT = 820;

// Sent prompts, recalled with the arrow keys in the composer (like a shell history).
const PROMPT_HISTORY_KEY = 'spock.promptHistory';
const PROMPT_HISTORY_LIMIT = 100;

const S = {
  shell: {
    display: 'flex',
    height: '100vh',
    width: '100%',
    overflow: 'hidden',
    background: '#f4efe6',
    color: '#2a2521',
    fontFamily: "'IBM Plex Sans', sans-serif",
    fontSize: 15,
    WebkitFontSmoothing: 'antialiased',
  },
  sidebarBase: {
    background: '#fbf8f1',
    borderRight: '1px solid #e6dfd1',
    display: 'flex',
    flexDirection: 'column',
  },
  brandRow: { display: 'flex', alignItems: 'center', gap: 10, padding: '18px 18px 14px' },
  brandTile: {
    width: 30,
    height: 30,
    borderRadius: 9,
    background: '#bd5d3a',
    display: 'flex',
    alignItems: 'center',
    justifyContent: 'center',
    flex: '0 0 auto',
    overflow: 'hidden',
  },
  brandName: {
    fontFamily: "'Newsreader', serif",
    fontSize: 21,
    fontWeight: 600,
    letterSpacing: '-0.01em',
  },
  newChatBtn: {
    width: '100%',
    display: 'flex',
    alignItems: 'center',
    gap: 9,
    padding: '10px 13px',
    background: '#fffefb',
    border: '1px solid #e6dfd1',
    borderRadius: 10,
    fontSize: 14,
    fontWeight: 500,
    color: '#2a2521',
    textAlign: 'left',
    transition: 'border-color .15s',
  },
  sectionLabel: {
    fontFamily: "'IBM Plex Mono', monospace",
    fontSize: 10,
    letterSpacing: '0.13em',
    textTransform: 'uppercase',
    color: '#8a8175',
    padding: '6px 8px 8px',
  },
  header: {
    display: 'flex',
    alignItems: 'center',
    gap: 12,
    padding: '13px 22px',
    borderBottom: '1px solid #ece4d5',
    background: 'rgba(244,239,230,0.85)',
    backdropFilter: 'blur(8px)',
    position: 'relative',
    zIndex: 10,
  },
  modelBtn: {
    display: 'flex',
    alignItems: 'center',
    gap: 8,
    padding: '7px 13px',
    background: '#fffefb',
    border: '1px solid #e6dfd1',
    borderRadius: 9,
    fontSize: 13.5,
    fontWeight: 500,
    color: '#2a2521',
  },
  mono: { fontFamily: "'IBM Plex Mono', monospace" },
  messageColumn: {
    maxWidth: 760,
    margin: '0 auto',
    padding: '30px 26px 40px',
    display: 'flex',
    flexDirection: 'column',
    gap: 30,
  },
  userBubble: {
    maxWidth: '82%',
    background: '#fffefb',
    border: '1px solid #ece3d3',
    borderRadius: '15px 15px 5px 15px',
    padding: '12px 16px',
    fontSize: 15,
    lineHeight: 1.62,
    color: '#2a2521',
    whiteSpace: 'pre-wrap',
    wordBreak: 'break-word',
  },
  speaker: {
    fontFamily: "'IBM Plex Mono', monospace",
    fontSize: 10.5,
    letterSpacing: '0.14em',
    textTransform: 'uppercase',
    color: '#bd5d3a',
    fontWeight: 500,
  },
  quietBtn: { border: 'none', background: 'none', fontSize: 12.5, color: '#8a8175', padding: 0 },
  composerBar: {
    display: 'flex',
    alignItems: 'flex-end',
    gap: 9,
    background: '#fffefb',
    border: '1px solid #e0d5c2',
    borderRadius: 18,
    padding: '9px 9px 9px 14px',
    boxShadow: '0 4px 16px rgba(42,37,33,0.05)',
  },
  textarea: {
    flex: 1,
    border: 'none',
    outline: 'none',
    background: 'none',
    resize: 'none',
    fontSize: 15.5,
    lineHeight: 1.55,
    color: '#2a2521',
    padding: '6px 0',
    maxHeight: 200,
    fontFamily: "'IBM Plex Sans', sans-serif",
  },
  fieldLabel: {
    display: 'block',
    fontFamily: "'IBM Plex Mono', monospace",
    fontSize: 10.5,
    letterSpacing: '0.12em',
    textTransform: 'uppercase',
    color: '#8a8175',
    marginBottom: 8,
  },
  field: {
    width: '100%',
    padding: '11px 13px',
    border: '1px solid #e0d5c2',
    borderRadius: 10,
    fontFamily: "'IBM Plex Mono', monospace",
    fontSize: 13,
    color: '#2a2521',
    background: '#fffefb',
    outline: 'none',
  },
  modalScrim: {
    position: 'fixed',
    inset: 0,
    zIndex: 50,
    background: 'rgba(42,37,33,0.4)',
    display: 'flex',
    alignItems: 'center',
    justifyContent: 'center',
    padding: 20,
  },
  modal: {
    width: 540,
    maxWidth: '100%',
    maxHeight: '90vh',
    overflowY: 'auto',
    background: '#faf6ee',
    border: '1px solid #e6dfd1',
    borderRadius: 18,
    boxShadow: '0 24px 70px rgba(42,37,33,0.3)',
  },
};

export default class App extends React.Component {
  static defaultProps = {
    systemPrompt: '',
    temperature: 0.7,
    enterToSend: true,
  };

  state = {
    conversations: [],
    activeId: null,
    input: '',
    draftImages: [],
    streaming: false,
    showSettings: false,
    settingsPrompt: false,
    showModelMenu: false,
    settings: { ...DEFAULT_SETTINGS },
    models: [],
    modelsLoading: false,
    modelsError: '',
    usage: null,
    isMobile: false,
    sidebarOpen: false,
    sidebarCollapsed: false,
    editingIndex: -1,
    editText: '',
    editingConvId: null,
    editingTitleText: '',
    pendingDelete: null,
    elapsed: 0,
  };

  msgRef = React.createRef();
  inputRef = React.createRef();
  fileRef = React.createRef();

  // Arrow-key prompt history: sent prompts oldest first, the list being browsed (fixed while
  // browsing), the entry being shown (-1 when not browsing), and what was in the composer before
  // browsing started.
  promptHistory = [];
  historyList = [];
  historyIndex = -1;
  historyDraft = '';

  // ---------------------------------------------------------------- lifecycle

  componentDidMount() {
    try {
      const saved = JSON.parse(localStorage.getItem('spock.settings') || 'null');
      if (saved && saved.baseUrl) {
        this.setState((st) => ({ settings: { ...st.settings, ...saved } }));
      }
    } catch {
      /* ignore malformed storage */
    }
    try {
      if (localStorage.getItem('spock.sidebarCollapsed') === 'true') {
        this.setState({ sidebarCollapsed: true });
      }
    } catch {
      /* ignore malformed storage */
    }
    try {
      const saved = JSON.parse(localStorage.getItem(PROMPT_HISTORY_KEY) || 'null');
      if (Array.isArray(saved)) this.promptHistory = saved.filter((p) => typeof p === 'string');
    } catch {
      /* ignore malformed storage */
    }
    try {
      const saved = JSON.parse(localStorage.getItem('spock.conversations') || 'null');
      if (Array.isArray(saved) && saved.length) this.setState({ conversations: saved });
    } catch {
      /* ignore malformed storage */
    }
    // Render from localStorage immediately (above), then reconcile with the backend once
    // reachable — the router is the durable copy going forward, localStorage is now just the
    // offline-friendly cache for instant first paint.
    this.loadConversationsRemote();
    this.handleResize();
    window.addEventListener('resize', this.handleResize);
  }

  componentWillUnmount() {
    window.removeEventListener('resize', this.handleResize);
    clearInterval(this.tickTimer);
    if (this.controller) this.controller.abort();
  }

  componentDidUpdate(prevProps, prevState) {
    const el = this.msgRef.current;
    if (el) {
      const shouldStick =
        this.state.streaming || prevState.activeId !== this.state.activeId || this.forceScroll;
      if (shouldStick) {
        el.scrollTop = el.scrollHeight;
        this.forceScroll = false;
      }
      el.querySelectorAll('pre code:not([data-hl])').forEach((block) => {
        try {
          hljs.highlightElement(block);
        } catch {
          /* unknown language — leave unhighlighted */
        }
        block.setAttribute('data-hl', '1');
      });
    }
    this.autoGrow();
  }

  handleResize = () => {
    const isMobile = window.innerWidth < MOBILE_BREAKPOINT;
    if (isMobile !== this.state.isMobile) this.setState({ isMobile });
  };

  autoGrow() {
    const t = this.inputRef.current;
    if (!t) return;
    t.style.height = 'auto';
    t.style.height = `${Math.min(t.scrollHeight, 200)}px`;
  }

  // ------------------------------------------------------------------ helpers

  persistConversations = () => {
    try {
      localStorage.setItem('spock.conversations', JSON.stringify(this.state.conversations));
    } catch {
      /* quota — non-fatal */
    }
  };

  persistSettings(settings) {
    try {
      localStorage.setItem('spock.settings', JSON.stringify(settings));
    } catch {
      /* quota — non-fatal */
    }
  }

  // -------------------------------------------------- backend conversation sync
  //
  // Same-origin relative paths, independent of settings.baseUrl (which points at whichever LLM
  // provider the client is configured to talk to for completions — unrelated to this router's own
  // storage for its own bundled chat client). Every call here is best-effort: a failure is logged
  // and swallowed rather than surfaced, since localStorage already holds a usable copy and a
  // personal LAN router is allowed to be occasionally unreachable without breaking the chat UI.

  toPersistableMessages(messages) {
    return messages.map(({ role, content, images }) => ({
      role,
      content,
      images: images || [],
    }));
  }

  async loadConversationsRemote() {
    try {
      const res = await fetch('/api/conversations');
      if (!res.ok) return;
      const remote = await res.json();
      if (!Array.isArray(remote)) return;
      const conversations = remote.map((r) => ({
        id: r.id,
        title: r.title,
        messages: r.messages || [],
      }));
      this.setState({ conversations }, this.persistConversations);
    } catch {
      /* router unreachable — keep whatever localStorage already loaded */
    }
  }

  syncActiveConversationRemote() {
    const conv = this.activeConv();
    if (!conv) return;
    fetch(`/api/conversations/${encodeURIComponent(conv.id)}`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        title: conv.title,
        messages: this.toPersistableMessages(conv.messages),
      }),
    }).catch(() => {
      /* best-effort */
    });
  }

  deleteConversationRemote(id) {
    fetch(`/api/conversations/${encodeURIComponent(id)}`, { method: 'DELETE' }).catch(() => {
      /* best-effort */
    });
  }

  renameConversationRemote(id, title) {
    fetch(`/api/conversations/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ title }),
    }).catch(() => {
      /* best-effort */
    });
  }

  activeConv() {
    return this.state.conversations.find((c) => c.id === this.state.activeId);
  }

  preset() {
    return PRESETS[this.state.settings.provider] || PRESETS.custom;
  }

  isConfigured() {
    const { baseUrl, model, apiKey } = this.state.settings;
    return !!baseUrl && !!model && (!this.preset().needsKey || !!apiKey);
  }

  renderMarkdown(content) {
    const html = DOMPurify.sanitize(marked.parse(content || ''));
    return <div className="spock-md" dangerouslySetInnerHTML={{ __html: html }} />;
  }

  // --------------------------------------------------------------- navigation

  newChat = () =>
    this.setState({ activeId: null, sidebarOpen: false, usage: null }, this.focusComposer);

  selectConv = (id) => {
    this.forceScroll = true;
    this.setState({ activeId: id, sidebarOpen: false }, this.focusComposer);
  };

  /**
   * After switching conversations, puts the cursor back in the message box (the sidebar entries
   * aren't focusable, so a click otherwise leaves focus on the page and ↑/↓ scroll it) and ends
   * any history browsing, putting back what you had typed rather than leaving a recalled prompt
   * in the box. Focusing is skipped on phones, where it would pop up the keyboard.
   */
  focusComposer = () => {
    if (this.historyIndex !== -1) {
      this.historyIndex = -1;
      this.setState({ input: this.historyDraft }, () => this.autoGrow());
    }
    if (!this.state.isMobile) this.inputRef.current?.focus();
  };

  toggleSidebar = () => {
    if (this.state.isMobile) {
      this.setState((st) => ({ sidebarOpen: !st.sidebarOpen }));
      return;
    }
    this.setState((st) => {
      const collapsed = !st.sidebarCollapsed;
      try {
        localStorage.setItem('spock.sidebarCollapsed', String(collapsed));
      } catch {
        /* quota — non-fatal */
      }
      return { sidebarCollapsed: collapsed };
    });
  };

  deleteConv = (id, title, e) => {
    e.stopPropagation();
    this.setState({ pendingDelete: { id, title } });
  };

  cancelDeleteConv = () => this.setState({ pendingDelete: null });

  confirmDeleteConv = () => {
    const pending = this.state.pendingDelete;
    if (!pending) return;
    const { id } = pending;
    this.setState(
      (st) => ({
        conversations: st.conversations.filter((c) => c.id !== id),
        activeId: st.activeId === id ? null : st.activeId,
        pendingDelete: null,
      }),
      () => {
        this.persistConversations();
        this.deleteConversationRemote(id);
      },
    );
  };

  startRenameConv = (id, currentTitle, e) => {
    e.stopPropagation();
    this.setState({ editingConvId: id, editingTitleText: currentTitle || '' });
  };

  cancelRenameConv = () => this.setState({ editingConvId: null, editingTitleText: '' });

  commitRenameConv = () => {
    const id = this.state.editingConvId;
    const title = this.state.editingTitleText.trim();
    const conv = this.state.conversations.find((c) => c.id === id);
    if (!id || !title || !conv || title === conv.title) {
      this.cancelRenameConv();
      return;
    }
    this.setState(
      (st) => ({
        conversations: st.conversations.map((c) => (c.id === id ? { ...c, title } : c)),
        editingConvId: null,
        editingTitleText: '',
      }),
      () => {
        this.persistConversations();
        this.renameConversationRemote(id, title);
      },
    );
  };

  // ----------------------------------------------------------------- composer

  handleKeyDown = (e) => {
    if (e.key === 'ArrowUp' || e.key === 'ArrowDown' || e.key === 'Escape') {
      this.handleHistoryKey(e);
      return;
    }
    if (e.key !== 'Enter') return;
    const sendsOnEnter = this.props.enterToSend !== false;
    if (sendsOnEnter && !e.shiftKey) {
      e.preventDefault();
      this.send();
    } else if (!sendsOnEnter && (e.metaKey || e.ctrlKey)) {
      e.preventDefault();
      this.send();
    }
  };

  /**
   * Up recalls the previous sent prompt, Down the next one and then the draft you were typing,
   * Escape goes back to the draft. Up only acts with the caret on the first line and Down on the
   * last, so the arrows still move around inside a multi-line prompt. A recalled prompt can be
   * edited before sending; editing it ends browsing.
   */
  handleHistoryKey = (e) => {
    if (e.shiftKey || e.altKey || e.metaKey || e.ctrlKey || e.nativeEvent.isComposing) return;
    const t = e.currentTarget;
    const browsing = this.historyIndex !== -1;
    if (!browsing) this.historyList = this.historyEntries();
    const history = this.historyList;
    let next;
    if (e.key === 'Escape') {
      if (!browsing) return;
      next = -1;
    } else if (e.key === 'ArrowUp') {
      const onFirstLine = !t.value.slice(0, t.selectionStart).includes('\n');
      if (!onFirstLine || t.selectionStart !== t.selectionEnd || history.length === 0) return;
      if (!browsing) {
        this.historyDraft = this.state.input;
        next = history.length - 1;
      } else {
        next = Math.max(0, this.historyIndex - 1);
      }
    } else {
      const onLastLine = !t.value.slice(t.selectionEnd).includes('\n');
      if (!browsing || !onLastLine || t.selectionStart !== t.selectionEnd) return;
      next = this.historyIndex + 1 < history.length ? this.historyIndex + 1 : -1;
    }
    e.preventDefault();
    this.historyIndex = next;
    const input = next === -1 ? this.historyDraft : history[next];
    this.setState({ input }, () => {
      this.autoGrow();
      const el = this.inputRef.current;
      if (el) el.setSelectionRange(input.length, input.length);
    });
  };

  /**
   * The prompts ↑ walks back through, oldest first: everything sent before, then the open
   * conversation's own prompts last, so ↑ starts with this conversation (including ones sent
   * before prompt history existed) and continues into earlier ones.
   */
  historyEntries() {
    const conv = this.activeConv();
    const own = (conv?.messages || [])
      .filter((m) => m.role === 'user' && typeof m.content === 'string' && m.content.trim())
      .map((m) => m.content);
    const ownSet = new Set(own);
    return [...this.promptHistory.filter((p) => !ownSet.has(p)), ...own];
  }

  /** Adds a sent prompt to the arrow-key history (skipping an immediate repeat) and saves it. */
  recordPrompt(text) {
    this.historyIndex = -1;
    this.historyDraft = '';
    if (!text || this.promptHistory[this.promptHistory.length - 1] === text) return;
    this.promptHistory = [...this.promptHistory, text].slice(-PROMPT_HISTORY_LIMIT);
    try {
      localStorage.setItem(PROMPT_HISTORY_KEY, JSON.stringify(this.promptHistory));
    } catch {
      /* quota — non-fatal */
    }
  }

  handleFiles = (e) => {
    [...e.target.files].forEach((file) => {
      const reader = new FileReader();
      reader.onload = () =>
        this.setState((st) => ({
          draftImages: [...st.draftImages, { name: file.name, url: reader.result }],
        }));
      reader.readAsDataURL(file);
    });
    e.target.value = '';
  };

  removeDraftImage = (index) =>
    this.setState((st) => ({ draftImages: st.draftImages.filter((_, i) => i !== index) }));

  useSuggestion = (text) =>
    this.setState({ input: text }, () => {
      this.inputRef.current?.focus();
      this.autoGrow();
    });

  // ---------------------------------------------------------------- streaming

  send = () => {
    const text = this.state.input.trim();
    if ((!text && this.state.draftImages.length === 0) || this.state.streaming) return;

    // Not connected yet — collect provider details, then resume this send.
    if (!this.isConfigured()) {
      this.setState({ showSettings: true, settingsPrompt: true });
      return;
    }

    this.recordPrompt(text);
    const existing = this.activeConv();
    const conv = existing || { id: `c${Date.now()}`, title: (text || 'Image').slice(0, 44), messages: [] };
    const nextConv = {
      ...conv,
      title: conv.messages.length === 0 ? (text || 'New chat').slice(0, 44) : conv.title,
      messages: [
        ...conv.messages,
        { role: 'user', content: text, images: this.state.draftImages.map((i) => i.url) },
        { role: 'assistant', content: '', pending: true },
      ],
    };

    this.forceScroll = true;
    this.setState(
      (st) => ({
        conversations: [nextConv, ...st.conversations.filter((c) => c.id !== conv.id)],
        activeId: conv.id,
        input: '',
        draftImages: [],
        streaming: true,
        usage: null,
      }),
      () => {
        this.autoGrow();
        this.stream();
      },
    );
  };

  buildMessages(conv) {
    const system = (this.props.systemPrompt || '').trim();
    const head = system ? [{ role: 'system', content: system }] : [];
    // Drop the trailing placeholder assistant message.
    return head.concat(
      conv.messages.slice(0, -1).map((m) => {
        if (m.role === 'user' && m.images?.length) {
          return {
            role: 'user',
            content: [
              { type: 'text', text: m.content },
              ...m.images.map((url) => ({ type: 'image_url', image_url: { url } })),
            ],
          };
        }
        return { role: m.role, content: m.content };
      }),
    );
  }

  async stream() {
    const conv = this.activeConv();
    if (!conv) {
      this.finalize();
      return;
    }

    const { settings } = this.state;
    this.streamStart = Date.now();
    clearInterval(this.tickTimer);
    this.tickTimer = setInterval(
      () => this.setState({ elapsed: Date.now() - this.streamStart }),
      100,
    );
    this.setState({ elapsed: 0 });

    this.controller = new AbortController();
    const headers = { 'Content-Type': 'application/json' };
    if (settings.apiKey) headers.Authorization = `Bearer ${settings.apiKey}`;

    try {
      const res = await fetch(`${settings.baseUrl.replace(/\/+$/, '')}/chat/completions`, {
        method: 'POST',
        headers,
        signal: this.controller.signal,
        body: JSON.stringify({
          model: settings.model,
          messages: this.buildMessages(conv),
          temperature: this.props.temperature ?? 0.7,
          stream: true,
          stream_options: { include_usage: true },
        }),
      });

      if (!res.ok) {
        const body = await res.text().catch(() => '');
        throw new Error(`HTTP ${res.status} — ${(body || res.statusText).slice(0, 280)}`);
      }

      // Providers that ignore `stream: true` still return a normal completion.
      if (!res.body) {
        const json = await res.json();
        this.appendDelta(json.choices?.[0]?.message?.content || '');
        this.finalize();
        return;
      }

      const reader = res.body.getReader();
      const decoder = new TextDecoder();
      let buffer = '';

      for (;;) {
        const { done, value } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });

        let nl;
        while ((nl = buffer.indexOf('\n')) >= 0) {
          const line = buffer.slice(0, nl).trim();
          buffer = buffer.slice(nl + 1);
          if (!line || line.startsWith(':') || !line.startsWith('data:')) continue;
          const data = line.slice(5).trim();
          if (data === '[DONE]') continue;
          try {
            const json = JSON.parse(data);
            const delta = json.choices?.[0]?.delta?.content;
            if (delta) this.appendDelta(delta);
            if (json.usage) this.setState({ usage: json.usage });
          } catch {
            /* partial JSON chunk — the next read completes it */
          }
        }
      }
      this.finalize();
    } catch (err) {
      if (err.name !== 'AbortError') this.appendDelta(`\n\n**⚠ Request failed.** ${err.message}`);
      this.finalize();
    }
  }

  /** Mutate the trailing assistant message of the active conversation. */
  updateLastMessage(fn) {
    this.setState((st) => ({
      conversations: st.conversations.map((c) => {
        if (c.id !== st.activeId) return c;
        const messages = [...c.messages];
        const last = messages[messages.length - 1];
        if (last) messages[messages.length - 1] = fn(last);
        return { ...c, messages };
      }),
    }));
  }

  appendDelta(text) {
    this.updateLastMessage((last) => ({ ...last, content: last.content + text }));
  }

  finalize() {
    clearInterval(this.tickTimer);
    this.tickTimer = null;
    const duration = this.streamStart ? (Date.now() - this.streamStart) / 1000 : null;

    this.setState(
      (st) => ({
        streaming: false,
        elapsed: 0,
        conversations: st.conversations.map((c) => {
          if (c.id !== st.activeId) return c;
          const messages = [...c.messages];
          const last = messages[messages.length - 1];
          if (last) {
            messages[messages.length - 1] = {
              ...last,
              pending: false,
              duration: last.content ? duration : null,
            };
          }
          return { ...c, messages };
        }),
      }),
      () => {
        this.persistConversations();
        this.syncActiveConversationRemote();
      },
    );

    this.streamStart = null;
    this.controller = null;
  }

  stop = () => this.controller?.abort();

  regenerate = () => {
    const conv = this.activeConv();
    if (this.state.streaming || !conv) return;
    let messages = [...conv.messages];
    if (messages.at(-1)?.role === 'assistant') messages = messages.slice(0, -1);
    messages.push({ role: 'assistant', content: '', pending: true });

    this.forceScroll = true;
    this.setState(
      (st) => ({
        conversations: st.conversations.map((c) => (c.id === conv.id ? { ...c, messages } : c)),
        streaming: true,
        usage: null,
      }),
      () => this.stream(),
    );
  };

  saveEdit = (index) => {
    const conv = this.activeConv();
    const text = this.state.editText.trim();
    if (!text || !conv) return;

    const previous = conv.messages[index];
    const messages = [
      ...conv.messages.slice(0, index),
      { role: 'user', content: text, images: previous?.images || [] },
      { role: 'assistant', content: '', pending: true },
    ];

    this.forceScroll = true;
    this.setState(
      (st) => ({
        conversations: st.conversations.map((c) => (c.id === conv.id ? { ...c, messages } : c)),
        editingIndex: -1,
        editText: '',
        streaming: true,
        usage: null,
      }),
      () => this.stream(),
    );
  };

  // --------------------------------------------------------- settings & model

  setProvider = (key) => {
    const preset = PRESETS[key];
    this.setState((st) => ({
      settings: {
        ...st.settings,
        provider: key,
        baseUrl: preset.baseUrl || st.settings.baseUrl,
        model: preset.model || st.settings.model,
      },
      models: [],
    }));
  };

  setField = (key) => (e) =>
    this.setState((st) => ({ settings: { ...st.settings, [key]: e.target.value } }));

  saveSettings = () => {
    this.persistSettings(this.state.settings);
    const resume = this.state.settingsPrompt && this.isConfigured();
    this.setState({ showSettings: false, settingsPrompt: false }, () => {
      if (resume) this.send();
    });
  };

  toggleModelMenu = () => {
    const open = !this.state.showModelMenu;
    this.setState({ showModelMenu: open });
    if (open && this.state.models.length === 0) this.loadModels();
  };

  loadModels = async () => {
    const { settings } = this.state;
    if (!settings.baseUrl) return;
    this.setState({ modelsLoading: true, modelsError: '' });
    try {
      const headers = {};
      if (settings.apiKey) headers.Authorization = `Bearer ${settings.apiKey}`;
      const res = await fetch(`${settings.baseUrl.replace(/\/+$/, '')}/models`, { headers });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const json = await res.json();
      const models = (json.data || json.models || [])
        .map((m) => m.id || m.name)
        .filter(Boolean)
        .sort();
      this.setState({
        models,
        modelsLoading: false,
        modelsError: models.length ? '' : 'No models returned.',
      });
    } catch {
      this.setState({ models: [], modelsLoading: false, modelsError: 'Could not reach provider.' });
    }
  };

  chooseModel = (model) => {
    const settings = { ...this.state.settings, model };
    this.setState({ settings, showModelMenu: false });
    this.persistSettings(settings);
  };

  // ------------------------------------------------------------------ renders

  renderSidebar() {
    const { conversations, activeId, isMobile, settings } = this.state;
    const style = isMobile
      ? {
          ...S.sidebarBase,
          position: 'fixed',
          zIndex: 40,
          top: 0,
          left: 0,
          bottom: 0,
          width: 282,
          boxShadow: '0 16px 50px rgba(42,37,33,0.22)',
        }
      : { ...S.sidebarBase, width: 250, flex: '0 0 250px', height: '100%' };

    return (
      <aside style={style}>
        <div style={S.brandRow}>
          <div style={S.brandTile}>
            <img
              src="./spock-logo.png"
              alt="Spock"
              style={{ width: '100%', height: '100%', objectFit: 'contain', padding: 1 }}
            />
          </div>
          <span style={S.brandName}>Spock</span>
        </div>

        <div style={{ padding: '4px 14px 12px' }}>
          <button className="sp-newchat" style={S.newChatBtn} onClick={this.newChat}>
            <span style={{ fontSize: 17, lineHeight: 1, color: '#bd5d3a', fontWeight: 500 }}>+</span>
            New chat
          </button>
        </div>

        <div className="spock-scroll" style={{ flex: 1, overflowY: 'auto', padding: '2px 10px 10px' }}>
          <div style={S.sectionLabel}>Conversations</div>
          {conversations.map((c) => {
            const isEditing = this.state.editingConvId === c.id;
            return (
              <div
                key={c.id}
                className="sp-conv"
                onClick={() => !isEditing && this.selectConv(c.id)}
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  gap: 6,
                  padding: '9px 10px',
                  borderRadius: 9,
                  fontSize: 13.5,
                  marginBottom: 2,
                  cursor: isEditing ? 'default' : 'pointer',
                  color: '#3a352f',
                  background: c.id === activeId ? '#efe7d6' : 'none',
                  fontWeight: c.id === activeId ? 500 : 400,
                }}
              >
                {isEditing ? (
                  <input
                    autoFocus
                    value={this.state.editingTitleText}
                    onClick={(e) => e.stopPropagation()}
                    onChange={(e) => this.setState({ editingTitleText: e.target.value })}
                    onBlur={this.commitRenameConv}
                    onKeyDown={(e) => {
                      if (e.key === 'Enter') this.commitRenameConv();
                      if (e.key === 'Escape') this.cancelRenameConv();
                    }}
                    style={{
                      flex: 1,
                      minWidth: 0,
                      font: 'inherit',
                      color: 'inherit',
                      background: '#fffefb',
                      border: '1px solid #bd5d3a',
                      borderRadius: 6,
                      padding: '2px 6px',
                      outline: 'none',
                    }}
                  />
                ) : (
                  <span
                    onDoubleClick={(e) => this.startRenameConv(c.id, c.title, e)}
                    style={{
                      overflow: 'hidden',
                      textOverflow: 'ellipsis',
                      whiteSpace: 'nowrap',
                      flex: 1,
                    }}
                  >
                    {c.title || 'New chat'}
                  </span>
                )}
                {!isEditing && (
                  <button
                    className="sp-rename"
                    onClick={(e) => this.startRenameConv(c.id, c.title, e)}
                    title="Rename"
                    style={{
                      border: 'none',
                      background: 'none',
                      color: '#b8ac9a',
                      fontSize: 12,
                      lineHeight: 1,
                      padding: '4px 6px',
                      borderRadius: 6,
                      opacity: 0.7,
                      transition: 'background-color .15s, color .15s',
                    }}
                  >
                    ✎
                  </button>
                )}
                {!isEditing && (
                  <button
                    className="sp-del"
                    onClick={(e) => this.deleteConv(c.id, c.title, e)}
                    title="Delete"
                    style={{
                      border: 'none',
                      background: 'none',
                      color: '#b8ac9a',
                      fontSize: 15,
                      lineHeight: 1,
                      padding: '4px 6px',
                      borderRadius: 6,
                      opacity: 0.7,
                      transition: 'background-color .15s, color .15s',
                    }}
                  >
                    ×
                  </button>
                )}
              </div>
            );
          })}
          {conversations.length === 0 && (
            <div
              style={{
                padding: '10px 8px',
                color: '#8a8175',
                fontSize: 13,
                fontStyle: 'italic',
                fontFamily: "'Newsreader', serif",
              }}
            >
              No conversations yet.
            </div>
          )}
        </div>

        <div
          style={{
            borderTop: '1px solid #ece4d5',
            padding: '12px 14px',
            display: 'flex',
            flexDirection: 'column',
            gap: 9,
          }}
        >
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, padding: '0 4px' }}>
            <span
              style={{
                width: 7,
                height: 7,
                borderRadius: '50%',
                background: this.isConfigured() ? '#5b9a6b' : '#c98a3a',
                flex: '0 0 auto',
              }}
            />
            <span
              style={{
                fontSize: 12,
                color: '#8a8175',
                overflow: 'hidden',
                textOverflow: 'ellipsis',
                whiteSpace: 'nowrap',
              }}
            >
              {this.preset().label} · {settings.model || 'no model'}
            </span>
          </div>
          <button
            className="sp-settings-btn"
            onClick={() =>
              this.setState({
                showSettings: true,
                sidebarOpen: false,
                modelsError: '',
                settingsPrompt: false,
              })
            }
            style={{
              width: '100%',
              display: 'flex',
              alignItems: 'center',
              gap: 8,
              padding: '9px 12px',
              background: 'none',
              border: '1px solid #e6dfd1',
              borderRadius: 9,
              fontSize: 13,
              fontWeight: 500,
              color: '#4a443d',
            }}
          >
            <span style={{ fontSize: 14 }}>⚙</span> Settings
          </button>
        </div>
      </aside>
    );
  }

  renderEmptyState() {
    return (
      <div
        style={{
          minHeight: '100%',
          display: 'flex',
          flexDirection: 'column',
          alignItems: 'center',
          justifyContent: 'center',
          padding: '40px 24px',
          textAlign: 'center',
        }}
      >
        <div
          style={{
            width: 86,
            height: 86,
            borderRadius: 24,
            background: '#bd5d3a',
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'center',
            marginBottom: 22,
            boxShadow: '0 8px 24px rgba(189,93,58,0.22)',
            overflow: 'hidden',
          }}
        >
          <img
            src="./spock-logo.png"
            alt="Spock"
            style={{ width: '100%', height: '100%', objectFit: 'contain', padding: 3 }}
          />
        </div>
        <h1
          style={{
            fontFamily: "'Newsreader', serif",
            fontWeight: 500,
            fontSize: 32,
            margin: '0 0 8px',
            letterSpacing: '-0.015em',
          }}
        >
          Good to see you.
        </h1>
        <p
          style={{
            margin: '0 0 30px',
            color: '#8a8175',
            fontSize: 15,
            maxWidth: 380,
            lineHeight: 1.6,
          }}
        >
          Spock here. Ask me anything — I'll reason it through with you.
        </p>
        <div
          style={{
            display: 'flex',
            flexWrap: 'wrap',
            gap: 10,
            justifyContent: 'center',
            maxWidth: 560,
          }}
        >
          {SUGGESTIONS.map((text) => (
            <button
              key={text}
              className="sp-sugg"
              onClick={() => this.useSuggestion(text)}
              style={{
                padding: '10px 15px',
                background: '#fffefb',
                border: '1px solid #e6dfd1',
                borderRadius: 11,
                fontFamily: "'Newsreader', serif",
                fontSize: 14.5,
                color: '#4a443d',
                textAlign: 'left',
                maxWidth: 260,
                transition: 'border-color .15s, transform .15s',
              }}
            >
              {text}
            </button>
          ))}
        </div>
      </div>
    );
  }

  renderUserMessage(m, index) {
    if (this.state.editingIndex === index) {
      return (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 9 }}>
          <textarea
            value={this.state.editText}
            onChange={(e) => this.setState({ editText: e.target.value })}
            rows={3}
            style={{
              width: '100%',
              resize: 'vertical',
              padding: '12px 14px',
              border: '1px solid #bd5d3a',
              borderRadius: 12,
              fontSize: 15,
              lineHeight: 1.6,
              color: '#2a2521',
              background: '#fffefb',
              outline: 'none',
            }}
          />
          <div style={{ display: 'flex', gap: 9, justifyContent: 'flex-end' }}>
            <button
              onClick={() => this.setState({ editingIndex: -1, editText: '' })}
              style={{
                padding: '7px 14px',
                border: '1px solid #e6dfd1',
                background: 'none',
                borderRadius: 8,
                fontSize: 13,
                color: '#6b635a',
              }}
            >
              Cancel
            </button>
            <button
              className="sp-save"
              onClick={() => this.saveEdit(index)}
              style={{
                padding: '7px 14px',
                border: 'none',
                background: '#bd5d3a',
                borderRadius: 8,
                fontSize: 13,
                fontWeight: 500,
                color: '#fff',
              }}
            >
              Save &amp; submit
            </button>
          </div>
        </div>
      );
    }

    return (
      <div style={{ display: 'flex', flexDirection: 'column', gap: 8, alignItems: 'flex-end' }}>
        {!!m.images?.length && (
          <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', justifyContent: 'flex-end' }}>
            {m.images.map((url, i) => (
              <img
                key={i}
                src={url}
                alt=""
                style={{
                  width: 120,
                  height: 120,
                  objectFit: 'cover',
                  borderRadius: 11,
                  border: '1px solid #ece3d3',
                }}
              />
            ))}
          </div>
        )}
        <div style={S.userBubble}>{m.content}</div>
        <button
          className="sp-quiet"
          onClick={() => this.setState({ editingIndex: index, editText: m.content })}
          style={{
            border: 'none',
            background: 'none',
            fontSize: 12,
            color: '#8a8175',
            padding: '1px 3px',
          }}
        >
          Edit
        </button>
      </div>
    );
  }

  renderAssistantMessage(m, isLast) {
    const { streaming, elapsed } = this.state;
    const showLive = m.pending && streaming && isLast;
    const showActions = isLast && !streaming && !!m.content;

    return (
      <div style={{ display: 'flex', flexDirection: 'column', gap: 11 }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
          <div style={S.speaker}>Spock</div>
          {showLive && (
            <span className="sp-pulse" style={{ ...S.mono, fontSize: 10.5, color: '#c4b9a6' }}>
              {formatDuration(elapsed / 1000)}
            </span>
          )}
        </div>

        {m.pending && !m.content && (
          <div
            className="sp-pulse"
            style={{
              fontFamily: "'Newsreader', serif",
              fontStyle: 'italic',
              fontSize: 16,
              color: '#8a8175',
            }}
          >
            Reasoning…
          </div>
        )}

        {this.renderMarkdown(m.content)}

        {showActions && (
          <div style={{ display: 'flex', gap: 16, marginTop: 1, alignItems: 'center' }}>
            <button className="sp-quiet" style={S.quietBtn} onClick={this.regenerate}>
              ↻ Regenerate
            </button>
            <button
              className="sp-quiet"
              style={S.quietBtn}
              onClick={() => navigator.clipboard?.writeText(m.content)}
            >
              Copy
            </button>
            {m.duration != null && (
              <span style={{ ...S.mono, fontSize: 11.5, color: '#c4b9a6', marginLeft: 'auto' }}>
                {formatDuration(m.duration)}
              </span>
            )}
          </div>
        )}
      </div>
    );
  }

  renderComposer() {
    const { input, draftImages, streaming, isMobile } = this.state;
    const canSend = !!input.trim() || draftImages.length > 0;

    return (
      <div
        style={{
          padding: '8px 26px 20px',
          background: 'linear-gradient(to top, #f4efe6 62%, rgba(244,239,230,0))',
        }}
      >
        <div style={{ maxWidth: isMobile ? '100%' : '78%', margin: '0 auto' }}>
          {draftImages.length > 0 && (
            <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', marginBottom: 9 }}>
              {draftImages.map((img, i) => (
                <div key={i} style={{ position: 'relative' }}>
                  <img
                    src={img.url}
                    alt=""
                    style={{
                      width: 58,
                      height: 58,
                      objectFit: 'cover',
                      borderRadius: 9,
                      border: '1px solid #ece3d3',
                    }}
                  />
                  <button
                    onClick={() => this.removeDraftImage(i)}
                    style={{
                      position: 'absolute',
                      top: -6,
                      right: -6,
                      width: 19,
                      height: 19,
                      borderRadius: '50%',
                      border: 'none',
                      background: '#2a2521',
                      color: '#fff',
                      fontSize: 12,
                      lineHeight: 1,
                      display: 'flex',
                      alignItems: 'center',
                      justifyContent: 'center',
                    }}
                  >
                    ×
                  </button>
                </div>
              ))}
            </div>
          )}

          <div style={S.composerBar}>
            <button
              className="sp-attach"
              title="Attach image"
              onClick={() => this.fileRef.current?.click()}
              style={{
                width: 34,
                height: 34,
                flex: '0 0 auto',
                border: 'none',
                background: 'none',
                borderRadius: 9,
                fontSize: 21,
                color: '#8a8175',
                lineHeight: 1,
                alignSelf: 'flex-end',
              }}
            >
              +
            </button>

            <textarea
              ref={this.inputRef}
              value={input}
              onChange={(e) => {
                this.historyIndex = -1;
                this.setState({ input: e.target.value });
              }}
              onKeyDown={this.handleKeyDown}
              placeholder={
                this.isConfigured()
                  ? 'Ask Spock…'
                  : 'Configure a provider in Settings to begin…'
              }
              rows={1}
              style={S.textarea}
            />

            {streaming ? (
              <button
                title="Stop"
                onClick={this.stop}
                style={{
                  width: 36,
                  height: 36,
                  flex: '0 0 auto',
                  border: 'none',
                  background: '#2a2521',
                  borderRadius: 11,
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'center',
                  alignSelf: 'flex-end',
                }}
              >
                <span style={{ width: 11, height: 11, background: '#f4efe6', borderRadius: 2 }} />
              </button>
            ) : (
              <button
                title="Send"
                onClick={this.send}
                style={{
                  width: 36,
                  height: 36,
                  flex: '0 0 auto',
                  border: 'none',
                  borderRadius: 11,
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'center',
                  alignSelf: 'flex-end',
                  transition: 'background .15s, transform .15s',
                  background: canSend ? '#bd5d3a' : '#d8cbb4',
                  cursor: canSend ? 'pointer' : 'default',
                }}
              >
                <span style={{ fontSize: 17, lineHeight: 1, color: '#fff' }}>↑</span>
              </button>
            )}
          </div>

          <div style={{ textAlign: 'center', marginTop: 9, fontSize: 11, color: '#8a8175' }}>
            Spock can make mistakes. Verify important information.
          </div>
        </div>
      </div>
    );
  }

  renderModelMenu() {
    const { models, modelsLoading, modelsError, settings } = this.state;
    return (
      <div style={{ position: 'fixed', inset: 0, zIndex: 45 }} onClick={this.toggleModelMenu}>
        <div
          onClick={(e) => e.stopPropagation()}
          style={{
            position: 'absolute',
            top: 54,
            left: '50%',
            transform: 'translateX(-50%)',
            width: 340,
            maxWidth: '88vw',
            background: '#fffefb',
            border: '1px solid #e6dfd1',
            borderRadius: 14,
            boxShadow: '0 18px 50px rgba(42,37,33,0.2)',
            overflow: 'hidden',
          }}
        >
          <div
            style={{
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'space-between',
              padding: '13px 15px',
              borderBottom: '1px solid #ece4d5',
            }}
          >
            <span style={{ fontFamily: "'Newsreader', serif", fontSize: 16, fontWeight: 600 }}>
              Choose a model
            </span>
            <button
              className="sp-refresh"
              onClick={this.loadModels}
              style={{ border: 'none', background: 'none', fontSize: 12, color: '#bd5d3a', padding: 0 }}
            >
              Refresh
            </button>
          </div>

          <div className="spock-scroll" style={{ maxHeight: 320, overflowY: 'auto', padding: 7 }}>
            {modelsLoading && (
              <div
                className="sp-pulse"
                style={{
                  padding: 18,
                  textAlign: 'center',
                  color: '#8a8175',
                  fontFamily: "'Newsreader', serif",
                  fontStyle: 'italic',
                }}
              >
                Fetching models…
              </div>
            )}
            {!!modelsError && !modelsLoading && (
              <div style={{ padding: '14px 13px', color: '#b06a3a', fontSize: 13, lineHeight: 1.5 }}>
                {modelsError} You can still type a model name in Settings.
              </div>
            )}
            {models.map((id) => (
              <button
                key={id}
                className="sp-modelopt"
                onClick={() => this.chooseModel(id)}
                style={{
                  width: '100%',
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 8,
                  padding: '10px 11px',
                  border: 'none',
                  borderRadius: 8,
                  ...S.mono,
                  fontSize: 12.5,
                  color: '#2a2521',
                  textAlign: 'left',
                  background: id === settings.model ? '#f4efe6' : 'none',
                  fontWeight: id === settings.model ? 500 : 400,
                }}
              >
                <span style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                  {id}
                </span>
                {id === settings.model && <span style={{ color: '#bd5d3a', fontSize: 13 }}>✓</span>}
              </button>
            ))}
          </div>

          <div
            style={{
              padding: '11px 15px',
              borderTop: '1px solid #ece4d5',
              fontSize: 12,
              color: '#8a8175',
            }}
          >
            Current:{' '}
            <span style={{ ...S.mono, color: '#6b635a' }}>{settings.model || 'none'}</span>
          </div>
        </div>
      </div>
    );
  }

  renderDeleteConfirm() {
    const { pendingDelete } = this.state;
    if (!pendingDelete) return null;

    return (
      <div style={S.modalScrim} onClick={this.cancelDeleteConv}>
        <div
          style={{ ...S.modal, width: 400 }}
          onClick={(e) => e.stopPropagation()}
        >
          <div style={{ padding: '22px 24px 20px' }}>
            <h2
              style={{
                fontFamily: "'Newsreader', serif",
                fontSize: 20,
                fontWeight: 600,
                margin: 0,
                letterSpacing: '-0.01em',
              }}
            >
              Delete conversation?
            </h2>
            <p style={{ margin: '10px 0 0', fontSize: 13.5, lineHeight: 1.55, color: '#6b635a' }}>
              “{pendingDelete.title || 'New chat'}” will be permanently deleted, on this device and
              on the server. This can't be undone.
            </p>
            <div style={{ display: 'flex', gap: 9, justifyContent: 'flex-end', marginTop: 20 }}>
              <button
                onClick={this.cancelDeleteConv}
                style={{
                  padding: '8px 16px',
                  border: '1px solid #e6dfd1',
                  background: 'none',
                  borderRadius: 8,
                  fontSize: 13,
                  color: '#6b635a',
                }}
              >
                Cancel
              </button>
              <button
                className="sp-save"
                onClick={this.confirmDeleteConv}
                style={{
                  padding: '8px 16px',
                  border: 'none',
                  background: '#bd5d3a',
                  borderRadius: 8,
                  fontSize: 13,
                  fontWeight: 500,
                  color: '#fff',
                }}
              >
                Delete
              </button>
            </div>
          </div>
        </div>
      </div>
    );
  }

  renderSettings() {
    const { settings, settingsPrompt, models, modelsLoading, modelsError } = this.state;
    const needsKey = this.preset().needsKey;
    const ready = this.isConfigured();

    return (
      <div style={S.modalScrim} onClick={() => this.setState({ showSettings: false, settingsPrompt: false })}>
        <div className="spock-scroll" style={S.modal} onClick={(e) => e.stopPropagation()}>
          <div
            style={{
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'space-between',
              padding: '20px 24px 16px',
              borderBottom: '1px solid #ece4d5',
              position: 'sticky',
              top: 0,
              background: '#faf6ee',
              zIndex: 2,
            }}
          >
            <div>
              <h2
                style={{
                  fontFamily: "'Newsreader', serif",
                  fontSize: 22,
                  fontWeight: 600,
                  margin: 0,
                  letterSpacing: '-0.01em',
                }}
              >
                Settings
              </h2>
              <p style={{ margin: '3px 0 0', fontSize: 13, color: '#8a8175' }}>
                Connect Spock to any OpenAI-compatible provider.
              </p>
            </div>
            <button
              className="sp-close"
              onClick={() => this.setState({ showSettings: false, settingsPrompt: false })}
              style={{
                border: 'none',
                background: 'none',
                fontSize: 24,
                color: '#8a8175',
                lineHeight: 1,
                padding: '0 4px',
              }}
            >
              ×
            </button>
          </div>

          <div style={{ padding: '22px 24px', display: 'flex', flexDirection: 'column', gap: 22 }}>
            {settingsPrompt && (
              <div
                style={{
                  display: 'flex',
                  gap: 11,
                  alignItems: 'flex-start',
                  padding: '13px 15px',
                  background: '#f3e7df',
                  border: '1px solid #e3c9ba',
                  borderRadius: 12,
                }}
              >
                <span style={{ fontSize: 16, lineHeight: 1.3 }}>✦</span>
                <div style={{ fontSize: 13.5, lineHeight: 1.55, color: '#7a4a36' }}>
                  Let's get you connected first. Add your provider details below and your message
                  will send automatically.
                </div>
              </div>
            )}

            <div>
              <label style={{ ...S.fieldLabel, marginBottom: 10 }}>Provider</label>
              <div style={{ display: 'grid', gridTemplateColumns: 'repeat(2, 1fr)', gap: 9 }}>
                {Object.entries(PRESETS).map(([key, p]) => {
                  const selected = settings.provider === key;
                  return (
                    <button
                      key={key}
                      onClick={() => this.setProvider(key)}
                      style={{
                        display: 'flex',
                        flexDirection: 'column',
                        gap: 3,
                        alignItems: 'flex-start',
                        textAlign: 'left',
                        padding: '12px 14px',
                        borderRadius: 11,
                        border: `1.5px solid ${selected ? '#bd5d3a' : '#e6dfd1'}`,
                        background: selected ? '#f3e7df' : '#fffefb',
                      }}
                    >
                      <span style={{ fontWeight: 600, fontSize: 14 }}>{p.label}</span>
                      <span style={{ fontSize: 11.5, color: '#9b9286' }}>{p.hint}</span>
                    </button>
                  );
                })}
              </div>
            </div>

            <div>
              <label style={S.fieldLabel}>Base URL</label>
              <input
                className="sp-field"
                value={settings.baseUrl}
                onChange={this.setField('baseUrl')}
                placeholder="https://api.openai.com/v1"
                style={S.field}
              />
            </div>

            <div>
              <label
                style={{
                  ...S.fieldLabel,
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                }}
              >
                <span>API Key</span>
                <span
                  style={{
                    textTransform: 'none',
                    letterSpacing: 0,
                    fontFamily: "'IBM Plex Sans', sans-serif",
                    color: '#8a8175',
                  }}
                >
                  {needsKey ? 'required' : 'not required'}
                </span>
              </label>
              <input
                className="sp-field"
                type="password"
                value={settings.apiKey}
                onChange={this.setField('apiKey')}
                placeholder="sk-…"
                style={S.field}
              />
              <p style={{ margin: '8px 0 0', fontSize: 11.5, color: '#8a8175', lineHeight: 1.5 }}>
                Stored only in this browser's local storage. Sent directly to your provider.
              </p>
            </div>

            <div>
              <label style={S.fieldLabel}>Model</label>
              <div style={{ display: 'flex', gap: 9 }}>
                <input
                  className="sp-field"
                  value={settings.model}
                  onChange={this.setField('model')}
                  placeholder="gpt-4o-mini"
                  style={{ ...S.field, flex: 1, width: 'auto' }}
                />
                <button
                  className="sp-fetch"
                  onClick={this.loadModels}
                  style={{
                    padding: '0 16px',
                    border: '1px solid #e0d5c2',
                    background: '#fffefb',
                    borderRadius: 10,
                    fontSize: 13,
                    fontWeight: 500,
                    color: '#4a443d',
                    whiteSpace: 'nowrap',
                  }}
                >
                  Fetch list
                </button>
              </div>

              {models.length > 0 && (
                <div style={{ display: 'flex', flexWrap: 'wrap', gap: 7, marginTop: 11 }}>
                  {models.slice(0, 24).map((id) => (
                    <button
                      key={id}
                      onClick={() =>
                        this.setState((st) => ({ settings: { ...st.settings, model: id } }))
                      }
                      style={{
                        padding: '6px 11px',
                        border: `1px solid ${id === settings.model ? '#bd5d3a' : '#e0d5c2'}`,
                        background: id === settings.model ? '#f3e7df' : '#fffefb',
                        borderRadius: 8,
                        ...S.mono,
                        fontSize: 11.5,
                        color: '#4a443d',
                      }}
                    >
                      {id}
                    </button>
                  ))}
                </div>
              )}

              {modelsLoading && (
                <div
                  className="sp-pulse"
                  style={{
                    marginTop: 10,
                    fontSize: 12.5,
                    color: '#8a8175',
                    fontStyle: 'italic',
                    fontFamily: "'Newsreader', serif",
                  }}
                >
                  Fetching models…
                </div>
              )}
              {!!modelsError && !modelsLoading && (
                <div style={{ marginTop: 10, fontSize: 12.5, color: '#b06a3a' }}>{modelsError}</div>
              )}
            </div>
          </div>

          <div
            style={{
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'space-between',
              gap: 12,
              padding: '16px 24px',
              borderTop: '1px solid #ece4d5',
              position: 'sticky',
              bottom: 0,
              background: '#faf6ee',
            }}
          >
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, fontSize: 12.5, color: '#8a8175' }}>
              <span
                style={{
                  width: 8,
                  height: 8,
                  borderRadius: '50%',
                  background: ready ? '#5b9a6b' : '#c98a3a',
                }}
              />
              {ready ? 'Ready to chat' : 'Provider not configured'}
            </div>
            <button
              className="sp-save"
              onClick={this.saveSettings}
              style={{
                padding: '11px 24px',
                border: 'none',
                background: '#bd5d3a',
                borderRadius: 11,
                fontSize: 14,
                fontWeight: 600,
                color: '#fff',
              }}
            >
              Save
            </button>
          </div>
        </div>
      </div>
    );
  }

  render() {
    const { isMobile, sidebarOpen, sidebarCollapsed, showSettings, showModelMenu, settings, usage } =
      this.state;
    const conv = this.activeConv();
    const messages = conv ? conv.messages : [];
    const usageText = formatUsage(usage);
    const showSidebar = isMobile ? sidebarOpen : !sidebarCollapsed;

    return (
      <div style={S.shell}>
        {isMobile && sidebarOpen && (
          <div
            onClick={() => this.setState({ sidebarOpen: false })}
            style={{ position: 'fixed', inset: 0, background: 'rgba(42,37,33,0.32)', zIndex: 35 }}
          />
        )}

        {showSidebar && this.renderSidebar()}

        <main
          style={{
            flex: '1 1 auto',
            minWidth: 0,
            height: '100%',
            display: 'flex',
            flexDirection: 'column',
            position: 'relative',
          }}
        >
          <header style={S.header}>
            <button
              onClick={this.toggleSidebar}
              title={showSidebar ? 'Hide sidebar' : 'Show sidebar'}
              style={{
                border: 'none',
                background: 'none',
                fontSize: 19,
                color: '#4a443d',
                padding: '2px 4px',
                lineHeight: 1,
              }}
            >
                ☰
              </button>
            <button className="sp-model-btn" onClick={this.toggleModelMenu} style={S.modelBtn}>
              <span style={{ width: 6, height: 6, borderRadius: '50%', background: '#bd5d3a' }} />
              {settings.model || 'Select model'}
              <span style={{ color: '#8a8175', fontSize: 11 }}>▾</span>
            </button>
            <div style={{ flex: 1 }} />
            {!!usageText && (
              <span style={{ ...S.mono, fontSize: 11.5, color: '#8a8175' }}>{usageText}</span>
            )}
          </header>

          <div
            ref={this.msgRef}
            className="spock-scroll"
            style={{ flex: 1, overflowY: 'auto', overflowX: 'hidden' }}
          >
            {messages.length === 0 ? (
              this.renderEmptyState()
            ) : (
              <div
                style={{
                  ...S.messageColumn,
                  maxWidth: isMobile ? '100%' : '78%',
                }}
              >
                {messages.map((m, i) => (
                  <div key={i} className="sp-fade">
                    {m.role === 'user'
                      ? this.renderUserMessage(m, i)
                      : this.renderAssistantMessage(m, i === messages.length - 1)}
                  </div>
                ))}
              </div>
            )}
          </div>

          {this.renderComposer()}
        </main>

        <input
          ref={this.fileRef}
          type="file"
          multiple
          accept="image/*"
          onChange={this.handleFiles}
          style={{ display: 'none' }}
        />

        {showModelMenu && this.renderModelMenu()}
        {showSettings && this.renderSettings()}
        {this.state.pendingDelete && this.renderDeleteConfirm()}
      </div>
    );
  }
}
