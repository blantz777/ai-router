import { useState } from 'react'

const MEALIE_BASE = 'http://synology.blantz.net:9925'

const C = {
  bg: '#0f1117',
  surface: '#1a1d27',
  surfaceAlt: '#22263a',
  border: '#2e3247',
  accent: '#7c6af7',
  accentSoft: 'rgba(124,106,247,0.15)',
  green: '#4ade80',
  greenSoft: 'rgba(74,222,128,0.12)',
  red: '#f87171',
  redSoft: 'rgba(248,113,113,0.12)',
  text: '#e8eaf6',
  muted: '#8b8fa8',
  dim: '#5a5f7a',
}

const formatDuration = (iso) => {
  if (!iso) return ''
  const m = iso.match(/PT(?:(\d+)H)?(?:(\d+)M)?/)
  if (!m) return iso
  return ((m[1] ? `${m[1]}h ` : '') + (m[2] ? `${m[2]}m` : '')).trim()
}

const isValidUrl = (s) => { try { new URL(s); return true } catch { return false } }

export default function App() {
  const [inputMode, setInputMode] = useState('ai') // 'ai' | 'url'
  const [prompt, setPrompt] = useState('')
  const [url, setUrl] = useState('')
  const [recipe, setRecipe] = useState(null)
  const [editedJson, setEditedJson] = useState('')
  const [stage, setStage] = useState('idle') // idle | generating | importing | review | saving | saved | error
  const [activeTab, setActiveTab] = useState('preview')
  const [error, setError] = useState('')
  const [savedSlug, setSavedSlug] = useState('')

  const generate = async () => {
    if (!prompt.trim()) return
    setStage('generating')
    setError('')
    setRecipe(null)
    try {
      const res = await fetch('/mealie/api/generate', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ prompt }),
      })
      if (!res.ok) {
        const err = await res.json()
        throw new Error(err.error || 'Generation failed')
      }
      const data = await res.json()
      setRecipe(data)
      setEditedJson(JSON.stringify(data, null, 2))
      setStage('review')
      setActiveTab('preview')
    } catch (e) {
      setError(e.message)
      setStage('error')
    }
  }

  const importUrl = async () => {
    if (!isValidUrl(url)) return
    setStage('importing')
    setError('')
    try {
      const res = await fetch('/mealie/api/import-url', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ url }),
      })
      if (!res.ok) {
        const err = await res.json()
        throw new Error(err.error || 'Import failed')
      }
      const data = await res.json()
      setSavedSlug(data.slug)
      setRecipe({ name: url })
      setStage('saved')
    } catch (e) {
      setError(e.message)
      setStage('error')
    }
  }

  const save = async () => {
    setStage('saving')
    setError('')
    try {
      const res = await fetch('/mealie/api/save', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: editedJson,
      })
      if (!res.ok) {
        const err = await res.json()
        throw new Error(err.error || 'Save failed')
      }
      const data = await res.json()
      setSavedSlug(data.slug)
      setStage('saved')
    } catch (e) {
      setError(e.message)
      setStage('error')
    }
  }

  const reset = () => {
    setStage('idle')
    setRecipe(null)
    setEditedJson('')
    setPrompt('')
    setUrl('')
    setError('')
    setSavedSlug('')
  }

  const s = {
    root: { minHeight: '100vh', background: C.bg },
    header: {
      background: C.surface,
      borderBottom: `1px solid ${C.border}`,
      padding: '18px 28px',
      display: 'flex',
      alignItems: 'center',
      gap: 12,
    },
    headerIcon: {
      width: 38, height: 38, borderRadius: 10,
      background: C.accentSoft, display: 'flex',
      alignItems: 'center', justifyContent: 'center', fontSize: 20,
    },
    headerTitle: { fontSize: 17, fontWeight: 600, letterSpacing: '-0.01em' },
    headerSub: { fontSize: 12, color: C.muted, marginTop: 2 },
    body: { padding: '28px', maxWidth: 820, margin: '0 auto' },
    label: {
      display: 'block', fontSize: 11, fontWeight: 700,
      textTransform: 'uppercase', letterSpacing: '0.07em',
      color: C.dim, marginBottom: 8,
    },
    modeTabs: {
      display: 'flex', gap: 2, marginBottom: 24,
      background: C.surface, borderRadius: 10, padding: 4,
      border: `1px solid ${C.border}`,
    },
    textarea: {
      width: '100%', background: C.surface,
      border: `1px solid ${C.border}`, borderRadius: 10,
      color: C.text, fontSize: 15, padding: '12px 14px',
      resize: 'vertical', minHeight: 90, outline: 'none',
      fontFamily: 'inherit', lineHeight: 1.5,
    },
    urlInput: {
      width: '100%', background: C.surface,
      border: `1px solid ${C.border}`, borderRadius: 10,
      color: C.text, fontSize: 15, padding: '12px 14px',
      outline: 'none', fontFamily: 'inherit',
    },
    urlHint: { fontSize: 12, color: C.dim, marginTop: 8, lineHeight: 1.5 },
    btn: {
      background: C.accent, color: '#fff', border: 'none',
      borderRadius: 10, fontSize: 14, fontWeight: 600,
      padding: '11px 22px', cursor: 'pointer',
    },
    btnOutline: {
      background: 'none', color: C.muted,
      border: `1px solid ${C.border}`, borderRadius: 10,
      fontSize: 14, fontWeight: 500, padding: '11px 22px', cursor: 'pointer',
    },
    btnGreen: {
      background: C.green, color: '#0a1a0a', border: 'none',
      borderRadius: 10, fontSize: 14, fontWeight: 700,
      padding: '11px 22px', cursor: 'pointer',
    },
    card: {
      background: C.surface, border: `1px solid ${C.border}`,
      borderRadius: 14, padding: '20px 22px', marginBottom: 16,
    },
    sectionTitle: {
      fontSize: 11, fontWeight: 700, textTransform: 'uppercase',
      letterSpacing: '0.08em', color: C.dim, marginBottom: 12,
    },
    metaChip: {
      background: C.accentSoft, border: `1px solid rgba(124,106,247,0.2)`,
      borderRadius: 20, padding: '4px 12px', fontSize: 12,
      color: C.accent, fontWeight: 500,
    },
    tag: {
      background: C.surfaceAlt, border: `1px solid ${C.border}`,
      borderRadius: 20, padding: '3px 10px', fontSize: 11, color: C.muted,
    },
    reviewTabs: {
      display: 'flex', gap: 2, marginBottom: 20,
      background: C.surface, borderRadius: 10, padding: 4,
      border: `1px solid ${C.border}`,
    },
    errorBox: {
      background: C.redSoft, border: `1px solid rgba(248,113,113,0.25)`,
      borderRadius: 10, padding: '12px 16px',
      color: C.red, fontSize: 13, marginBottom: 16,
    },
    successBox: {
      background: C.greenSoft, border: `1px solid rgba(74,222,128,0.25)`,
      borderRadius: 14, padding: '40px 24px', textAlign: 'center',
    },
    spinner: {
      display: 'flex', flexDirection: 'column',
      alignItems: 'center', justifyContent: 'center',
      padding: '60px 0', gap: 16, color: C.muted, fontSize: 14,
    },
    actionRow: {
      display: 'flex', gap: 10, justifyContent: 'flex-end', paddingTop: 16,
      borderTop: `1px solid ${C.border}`,
    },
    codeTextarea: {
      width: '100%', background: C.surfaceAlt,
      border: `1px solid ${C.border}`, borderRadius: 10,
      color: C.muted, fontSize: 12, padding: '16px',
      fontFamily: 'monospace', lineHeight: 1.6,
      minHeight: 400, resize: 'vertical', outline: 'none',
    },
  }

  const modeTab = (active) => ({
    flex: 1, padding: '8px 0', borderRadius: 7, border: 'none',
    fontSize: 13, fontWeight: 500, cursor: 'pointer',
    background: active ? C.accentSoft : 'none',
    color: active ? C.accent : C.muted,
  })

  const reviewTab = (active) => ({
    flex: 1, padding: '8px 0', borderRadius: 7, border: 'none',
    fontSize: 13, fontWeight: 500, cursor: 'pointer',
    background: active ? C.accentSoft : 'none',
    color: active ? C.accent : C.muted,
  })

  const urlValid = isValidUrl(url)

  return (
    <div style={s.root}>
      <div style={s.header}>
        <div style={s.headerIcon}>🍽️</div>
        <div>
          <div style={s.headerTitle}>Mealie Recipe Generator</div>
          <div style={s.headerSub}>AI-generated recipes → your cookbook</div>
        </div>
      </div>

      <div style={s.body}>

        {(stage === 'idle' || stage === 'error') && (
          <>
            {stage === 'error' && <div style={s.errorBox}>⚠ {error}</div>}

            <div style={s.modeTabs}>
              <button style={modeTab(inputMode === 'ai')} onClick={() => setInputMode('ai')}>
                ✦ Generate with AI
              </button>
              <button style={modeTab(inputMode === 'url')} onClick={() => setInputMode('url')}>
                🔗 Import from URL
              </button>
            </div>

            {inputMode === 'ai' && (
              <>
                <span style={s.label}>What recipe should Claude create?</span>
                <textarea
                  style={s.textarea}
                  placeholder="e.g. A spicy Thai basil chicken with jasmine rice, serves 4, ready in 30 minutes"
                  value={prompt}
                  onChange={e => setPrompt(e.target.value)}
                  onKeyDown={e => { if (e.key === 'Enter' && e.metaKey) generate() }}
                />
                <div style={{ marginTop: 12, display: 'flex', justifyContent: 'flex-end' }}>
                  <button
                    style={{ ...s.btn, opacity: prompt.trim() ? 1 : 0.5 }}
                    onClick={generate}
                    disabled={!prompt.trim()}
                  >
                    Generate Recipe ✦
                  </button>
                </div>
              </>
            )}

            {inputMode === 'url' && (
              <>
                <span style={s.label}>Recipe URL</span>
                <input
                  style={{ ...s.urlInput, borderColor: url && !urlValid ? C.red : C.border }}
                  type="url"
                  placeholder="https://www.seriouseats.com/some-great-recipe"
                  value={url}
                  onChange={e => setUrl(e.target.value)}
                  onKeyDown={e => { if (e.key === 'Enter' && urlValid) importUrl() }}
                />
                <div style={s.urlHint}>
                  Mealie will scrape the page and parse the recipe. Quality varies by site.
                  The recipe goes straight into Mealie without a review step.
                </div>
                <div style={{ marginTop: 16, display: 'flex', justifyContent: 'flex-end' }}>
                  <button
                    style={{ ...s.btn, opacity: urlValid ? 1 : 0.5 }}
                    onClick={importUrl}
                    disabled={!urlValid}
                  >
                    Import into Mealie →
                  </button>
                </div>
              </>
            )}
          </>
        )}

        {stage === 'generating' && (
          <div style={s.spinner}>
            <div style={{ fontSize: 36 }}>⏳</div>
            <div>Claude is crafting your recipe…</div>
            <div style={{ fontSize: 12, color: C.dim }}>Usually takes 5–10 seconds</div>
          </div>
        )}

        {stage === 'importing' && (
          <div style={s.spinner}>
            <div style={{ fontSize: 36 }}>🔗</div>
            <div>Mealie is scraping the page…</div>
            <div style={{ fontSize: 12, color: C.dim }}>This usually takes a few seconds</div>
          </div>
        )}

        {(stage === 'review' || stage === 'saving') && recipe && (
          <>
            <div style={s.reviewTabs}>
              <button style={reviewTab(activeTab === 'preview')} onClick={() => setActiveTab('preview')}>Preview</button>
              <button style={reviewTab(activeTab === 'json')} onClick={() => setActiveTab('json')}>Edit JSON</button>
            </div>

            {activeTab === 'preview' && (
              <>
                <div style={s.card}>
                  <div style={{ fontSize: 26, fontWeight: 700, letterSpacing: '-0.02em', marginBottom: 6 }}>
                    {recipe.name}
                  </div>
                  <div style={{ fontSize: 14, color: C.muted, lineHeight: 1.6, marginBottom: 16 }}>
                    {recipe.description}
                  </div>
                  <div style={{ display: 'flex', gap: 10, flexWrap: 'wrap', marginBottom: 10 }}>
                    {recipe.recipeYield && <span style={s.metaChip}>🍴 {recipe.recipeYield}</span>}
                    {recipe.prepTime && <span style={s.metaChip}>⏱ Prep {formatDuration(recipe.prepTime)}</span>}
                    {recipe.performTime && <span style={s.metaChip}>🔥 Cook {formatDuration(recipe.performTime)}</span>}
                    {recipe.totalTime && <span style={s.metaChip}>⏰ Total {formatDuration(recipe.totalTime)}</span>}
                  </div>
                  {recipe.tags?.length > 0 && (
                    <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
                      {recipe.tags.map(t => <span key={t} style={s.tag}>{t}</span>)}
                    </div>
                  )}
                </div>

                {recipe.recipeIngredient?.length > 0 && (
                  <div style={s.card}>
                    <div style={s.sectionTitle}>Ingredients</div>
                    {recipe.recipeIngredient.map((ing, i) => (
                      <div key={i} style={{
                        padding: '7px 0', fontSize: 14, color: C.text, lineHeight: 1.5,
                        borderBottom: i < recipe.recipeIngredient.length - 1 ? `1px solid ${C.border}` : 'none',
                      }}>{ing}</div>
                    ))}
                  </div>
                )}

                {recipe.recipeInstructions?.length > 0 && (
                  <div style={s.card}>
                    <div style={s.sectionTitle}>Instructions</div>
                    {recipe.recipeInstructions.map((step, i) => (
                      <div key={i} style={{ display: 'flex', gap: 14, marginBottom: 14, alignItems: 'flex-start' }}>
                        <div style={{
                          width: 26, height: 26, minWidth: 26, borderRadius: 8,
                          background: C.accentSoft, color: C.accent,
                          fontSize: 12, fontWeight: 700,
                          display: 'flex', alignItems: 'center', justifyContent: 'center', marginTop: 1,
                        }}>{i + 1}</div>
                        <div style={{ fontSize: 14, color: C.text, lineHeight: 1.6 }}>{step.text}</div>
                      </div>
                    ))}
                  </div>
                )}

                {recipe.nutrition && (
                  <div style={s.card}>
                    <div style={s.sectionTitle}>Nutrition (per serving)</div>
                    <div style={{ display: 'flex', gap: 24, flexWrap: 'wrap' }}>
                      {Object.entries(recipe.nutrition).map(([k, v]) => (
                        <div key={k} style={{ textAlign: 'center' }}>
                          <div style={{ fontSize: 16, fontWeight: 700, color: C.accent }}>{v}</div>
                          <div style={{ fontSize: 11, color: C.dim, textTransform: 'capitalize' }}>
                            {k.replace(/Content/, '').replace(/([A-Z])/g, ' $1').trim()}
                          </div>
                        </div>
                      ))}
                    </div>
                  </div>
                )}

                {recipe.notes?.length > 0 && (
                  <div style={s.card}>
                    <div style={s.sectionTitle}>Notes</div>
                    {recipe.notes.map((n, i) => (
                      <div key={i} style={{ marginBottom: 8 }}>
                        {n.title && <div style={{ fontSize: 13, fontWeight: 600, color: C.accent, marginBottom: 3 }}>{n.title}</div>}
                        <div style={{ fontSize: 14, color: C.muted, lineHeight: 1.6 }}>{n.text}</div>
                      </div>
                    ))}
                  </div>
                )}
              </>
            )}

            {activeTab === 'json' && (
              <textarea
                style={s.codeTextarea}
                value={editedJson}
                onChange={e => {
                  setEditedJson(e.target.value)
                  try { setRecipe(JSON.parse(e.target.value)) } catch {}
                }}
                spellCheck={false}
              />
            )}

            <div style={{ ...s.actionRow, marginTop: 16 }}>
              <button style={s.btnOutline} onClick={reset} disabled={stage === 'saving'}>Start Over</button>
              <button
                style={{ ...s.btnGreen, opacity: stage === 'saving' ? 0.6 : 1 }}
                onClick={save}
                disabled={stage === 'saving'}
              >
                {stage === 'saving' ? 'Saving…' : '✓ Save to Mealie'}
              </button>
            </div>
          </>
        )}

        {stage === 'saved' && (
          <div style={s.successBox}>
            <div style={{ fontSize: 40, marginBottom: 14 }}>✅</div>
            <div style={{ fontSize: 22, fontWeight: 700, color: C.green, marginBottom: 6 }}>Recipe saved!</div>
            <div style={{ fontSize: 14, color: C.muted, marginBottom: 24 }}>
              {savedSlug
                ? <><strong style={{ color: C.text }}>{recipe?.name}</strong> is now in your Mealie cookbook.</>
                : 'Your recipe is now in your Mealie cookbook.'
              }
            </div>
            <div style={{ display: 'flex', gap: 10, justifyContent: 'center', flexWrap: 'wrap' }}>
              {savedSlug && (
                <a
                  href={`${MEALIE_BASE}/recipe/${savedSlug}`}
                  target="_blank"
                  rel="noreferrer"
                  style={{
                    background: C.accent, color: '#fff', padding: '10px 20px',
                    borderRadius: 10, textDecoration: 'none', fontSize: 14, fontWeight: 600,
                  }}
                >
                  View in Mealie →
                </a>
              )}
              <button style={s.btnOutline} onClick={reset}>Add Another</button>
            </div>
          </div>
        )}

      </div>
    </div>
  )
}
