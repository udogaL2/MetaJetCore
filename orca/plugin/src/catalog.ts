// Генерирует gen-manifest.py из каталога моделей Orca — не править руками.
export const AGENTS = [
  {
    "value": "claude:opus",
    "label": "Claude · Opus 5.5"
  },
  {
    "value": "claude:fable",
    "label": "Claude · Fable 5.2"
  },
  {
    "value": "claude:sonnet",
    "label": "Claude · Sonnet 5.5"
  },
  {
    "value": "claude:haiku",
    "label": "Claude · Haiku 5.5"
  },
  {
    "value": "codex:gpt-6.2-sol",
    "label": "Codex · GPT-6.2-Sol"
  },
  {
    "value": "codex:gpt-6.2-astra",
    "label": "Codex · GPT-6.2-Astra"
  },
  {
    "value": "codex:gpt-6.1-terra",
    "label": "Codex · GPT-6.1 Terra"
  },
  {
    "value": "codex:gpt-6.1-sol",
    "label": "Codex · GPT-6.1-Sol"
  },
  {
    "value": "codex:gpt-6-astra",
    "label": "Codex · GPT-6-Astra"
  },
  {
    "value": "codex:gpt-6-sol",
    "label": "Codex · GPT-6-Sol"
  }
] as const
