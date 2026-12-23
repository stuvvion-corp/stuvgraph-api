# IA y Amazon Bedrock

Toda la IA pasa por **Amazon Bedrock** en `us-east-1`, con el **rol IAM de la instancia** (cadena de credenciales por defecto de AWS). No hay claves de API de terceros.

| Uso | Modelo por defecto | Variable |
|---|---|---|
| Texto y visión (Converse) | `us.anthropic.claude-sonnet-5-5` (perfil de inferencia US; en `us-east-1` Claude Sonnet 5.5 solo se sirve por inferencia entre regiones) | `AI_CHAT_MODEL` |
| Embeddings | `amazon.titan-embed-text-v2:0` (1024 dimensiones) | `AI_EMBEDDING_MODEL` |

Fuente del id del modelo: [model card de Claude Sonnet 5.5 en Bedrock](https://docs.aws.amazon.com/bedrock/latest/userguide/model-card-anthropic-claude-sonnet-5-5.html) (consultada 2026-12-12). Cambiar de modelo es solo cambiar la variable; si se cambia el de embeddings hay que re-indexar (la dimensión de la columna es 1024).

## Capacidades
| Operación | REST | GraphQL |
|---|---|---|
| Redactar desde brief (texto o valores por campo de un tipo) | `POST /api/v1/ai/generate` (+ `/stream` SSE) | `aiGenerate`, `aiGenerateEntry` |
| Reescribir (7 estilos, conserva HTML o Markdown) | `POST /api/v1/ai/rewrite` | `aiRewrite` |
| Traducir valores entre idiomas | `POST /api/v1/ai/translate` | `aiTranslate` |
| Meta SEO (title, description, slug, keywords) | `POST /api/v1/ai/seo` | `aiSeo` |
| Texto alternativo de imagen (PNG/JPEG/WebP/GIF ≤ 3,75 MB) | `POST /api/v1/ai/alt-text` (archivo) o `POST /api/v1/media/{id}/alt-text` (biblioteca) | — |
| Página completa con secciones, desde una descripción | `POST /api/v1/ai/generate` con `contentType` | `aiGenerateEntry` |
| Traducir o completar el SEO de todo un tipo | `POST /api/v1/ai/jobs` | — |
| Proponer un tipo de contenido desde una descripción | `POST /api/v1/ai/content-model` | `aiProposeContentType` |
| Búsqueda semántica / relacionados | `GET /api/v1/search`, `GET …/related` | `semanticSearch`, `Entry.related` |

## Controles
- Habilidad `ai:use` (claves) o rol de Management; módulo `module.ai` en el plan; cuota `ai.tokens.monthly` por organización (se suma desde `ai_generations`).
- Cada llamada queda en `ai_generations` (proyecto, organización, actor, operación, modelo, tokens, estado). El uso se envía a Management como métrica `ai.tokens` cada 5 min con `eventId` = id de la generación (idempotente).
- Prompts con el contenido del usuario dentro de `<input>` y regla de tratarlo como datos; salidas JSON filtradas a las claves esperadas y validadas (los tipos propuestos pasan por el mismo `SchemaValidator`).
- `format: HTML` en `/ai/generate` devuelve HTML para campos de texto enriquecido. Si una reescritura o traducción llega al máximo de salida se rechaza (422) en vez de devolver el texto cortado: hay que enviarlo por partes, como hace el panel.
- El texto alternativo desde la biblioteca envía al modelo la imagen reducida a 1080 px. `AI_VISION_MONTHLY_LIMIT` (30) limita cuántas se describen al mes por organización: súbelo si se va a usar en lote.
- La IA nunca guarda ni publica: devuelve borradores con `generationId`. Los trabajos en lote guardan propuestas aparte; se pausan al agotar la cuota y siguen cuando vuelve a haber.
- Embeddings: solo de contenido publicado, re-indexado asíncrono por outbox y solo si el texto cambió (hash), y solo para organizaciones con el módulo de IA.

## Requisitos en AWS (pendientes de autorizar; ver DESPLIEGUE.md)
1. Habilitar acceso a Claude Sonnet 5.5 y Titan Text Embeddings V2 en la consola de Bedrock (`us-east-1`).
2. Política en el rol de la instancia, limitada a esos modelos:
```json
{"Version": "2012-10-17", "Statement": [{
  "Effect": "Allow",
  "Action": ["bedrock:InvokeModel", "bedrock:InvokeModelWithResponseStream"],
  "Resource": [
    "arn:aws:bedrock:us-east-1:<cuenta>:inference-profile/us.anthropic.claude-sonnet-5-5",
    "arn:aws:bedrock:*::foundation-model/anthropic.claude-sonnet-5-5",
    "arn:aws:bedrock:us-east-1::foundation-model/amazon.titan-embed-text-v2:0"
  ]}]}
```
3. Alarma de coste de Bedrock en AWS Budgets (`budgets.tf`).

## Pendiente (fase 2)
- Bedrock Guardrails opcional (`AI_GUARDRAIL_ID`).
- Búsqueda híbrida (texto completo + vector con fusión de rangos).
