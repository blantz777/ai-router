// Provider presets — every entry is an OpenAI-compatible /v1 endpoint.
export const PRESETS = {
  openai: {
    label: 'OpenAI',
    hint: 'Cloud API',
    baseUrl: 'https://api.openai.com/v1',
    model: 'gpt-4o-mini',
    needsKey: true,
  },
  groq: {
    label: 'Groq',
    hint: 'Cloud API',
    baseUrl: 'https://api.groq.com/openai/v1',
    model: 'llama-3.3-70b-versatile',
    needsKey: true,
  },
  ollama: {
    label: 'Ollama',
    hint: 'Local · no key',
    baseUrl: 'http://defiant.blantz.net:8080/v1',
    model: 'llama3.2',
    needsKey: false,
  },
  custom: {
    label: 'Custom',
    hint: 'Any endpoint',
    baseUrl: 'http://defiant.blantz.net:8080/v1',
    model: '',
    needsKey: false,
  },
};

export const DEFAULT_SETTINGS = {
  provider: 'openai',
  baseUrl: PRESETS.openai.baseUrl,
  apiKey: '',
  model: PRESETS.openai.model,
};

export const SUGGESTIONS = [
  'Explain the Vulcan nerve pinch, scientifically',
  'Write a haiku about pure logic',
  'What does IDIC stand for',
  'Draft a calm reply to a tense email',
];

export function formatDuration(seconds) {
  if (seconds == null) return '';
  return seconds < 10 ? `${seconds.toFixed(1)}s` : `${Math.round(seconds)}s`;
}

export function formatUsage(u) {
  if (!u) return '';
  const inTok = u.prompt_tokens || 0;
  const outTok = u.completion_tokens || 0;
  const total = u.total_tokens || inTok + outTok;
  return `${inTok} in · ${outTok} out · ${total} tok`;
}
