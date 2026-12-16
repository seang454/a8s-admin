# Spring AI Dependencies Guide

A complete reference of all **56 Spring AI dependencies** available in Spring Initializr, grouped by category with when to use each one.

---

## 1. LLM / Chat Model Providers

Pick the AI model provider you want your Spring Boot service to call:

| Dependency | When to use it |
|---|---|
| **OpenAI** | Calling ChatGPT / GPT models (chat, embeddings, audio) and DALL-E image generation via OpenAI API. |
| **Anthropic Claude** | Calling Anthropic's Claude models (strong at coding, reasoning, long documents). |
| **Google GenAI** | Calling Google Gemini models via the Gemini API. |
| **DeepSeek** | Calling DeepSeek chat/reasoning models via DeepSeek API. |
| **Mistral AI** | Calling Mistral's open/commercial LLM models via Mistral API. |
| **Ollama** | Running open-source LLMs **locally** (Llama, Qwen, DeepSeek, Mistral) with zero API cost and full data privacy. |
| **Amazon Bedrock Converse** | Using AWS Bedrock's unified chat API (supports tool calling, multimodal input, streaming across AWS-hosted models like Claude/Llama/Nova). |

---

## 2. Embeddings, Image & Audio Models

Specialized media generation, transcription, and text vectorization models:

| Dependency | When to use it |
|---|---|
| **Google GenAI Embeddings** | Converting text into vector embeddings using Gemini (for RAG / semantic search). |
| **Google GenAI Image** | Generating images using Google Gemini/Imagen models. |
| **Google GenAI Text-to-Speech** | Converting text into spoken audio using Google Gemini TTS. |
| **Google GenAI Transcription** | Converting speech/audio files into text using Google Gemini. |
| **ElevenLabs** | High-quality, realistic text-to-speech (voice generation). |
| **Stability AI** | Generating images from text prompts using Stable Diffusion models. |
| **Amazon Bedrock** | Using AWS Bedrock's Cohere and Titan embedding models. |
| **Vertex AI Embeddings** | Using Google Cloud Vertex AI text & multimodal embedding models (enterprise GCP). |
| **PostgresML** | Generating text embeddings directly inside PostgreSQL via PostgresML. |
| **Transformers (ONNX) Embeddings** | Running local embedding models **inside your Java app** (no external API key or internet needed). |

---

## 3. Vector Databases & Managed RAG

Store and search vector embeddings for Retrieval-Augmented Generation (RAG). Pick **one** that matches your existing database or infrastructure:

| Dependency | When to use it |
|---|---|
| **PGvector Vector Database** | **Best default if you already use PostgreSQL** — adds vector search directly to Postgres. |
| **Redis Search and Query Vector Database** | Ultra-fast vector search if you already run Redis (with RediSearch). |
| **Chroma Vector Database** | Lightweight, easy open-source vector DB — great for local dev and prototypes. |
| **Qdrant Vector Database** | High-performance dedicated open-source vector search engine. |
| **Milvus Vector Database** | Large-scale, distributed open-source vector DB for heavy ML workloads. |
| **Weaviate Vector Database** | Open-source vector DB built to scale to billions of objects + hybrid search. |
| **Pinecone Vector Database** | Fully managed cloud vector DB (zero infra to host yourself). |
| **Elasticsearch Vector Database** | If you already use Elasticsearch and want vector + full-text hybrid search. |
| **OpenSearch Vector Database** | Open-source alternative to Elasticsearch for vector + text search. |
| **AWS OpenSearch Vector Database** | When running managed OpenSearch on AWS. |
| **Azure AI Search** | Managed enterprise vector/hybrid search on Microsoft Azure. |
| **Amazon Bedrock Knowledge Base** | Fully managed end-to-end AWS RAG (chunking, embeddings, retrieval handled by AWS). |
| **MongoDB Atlas Vector Database** | If your app already uses MongoDB Atlas in the cloud. |
| **Neo4j Vector Database** | Combining knowledge graphs + vector search (GraphRAG). |
| **Oracle Vector Database** | Enterprise apps already running Oracle Database 23ai. |
| **MariaDB Vector Database** | Apps already running MariaDB 11.7+. |
| **Apache Cassandra Vector Database** | High-throughput distributed apps already using Cassandra. |
| **Couchbase Vector Database** | Apps already using Couchbase NoSQL. |
| **GemFire Vector Database** | Enterprise apps using VMware GemFire in-memory data grid. |
| **Typesense Vector Database** | Fast, typo-tolerant search engine that also supports vector search. |
| **S3 Vector Database** | Low-cost vector storage backed by AWS S3 for very large datasets. |

---

## 4. Chat & Session Memory Repositories

Without memory, an LLM forgets previous messages in a conversation. Pick **one** to store chat history:

| Dependency | When to use it |
|---|---|
| **In-memory Chat Memory Repository** | Local dev / testing only (history is lost when the app restarts). |
| **JDBC Chat Memory Repository** | **Best default for production** — stores chat history in SQL databases (PostgreSQL, MySQL, etc.). |
| **Redis Chat Memory Repository** | Fast, distributed chat memory with TTL expiration across multiple microservice instances. |
| **MongoDB Chat Memory Repository** | Storing chat history in MongoDB. |
| **Cassandra Chat Memory Repository** | Storing chat history in Cassandra. |
| **Neo4j Chat Memory Repository** | Storing chat history in Neo4j graph DB. |
| **JDBC AI Session Repository** | Persisting full AI session state (beyond just chat messages) in a SQL database via JDBC. |

---

## 5. Document Readers (ETL / Loading Files into RAG)

Use these to extract text from files before chunking, embedding, and storing them in a Vector Database:

| Dependency | When to use it |
|---|---|
| **PDF Document Reader** | Reading `.pdf` files cleanly (uses Apache PDFBox). |
| **Markdown Document Reader** | Reading `.md` docs (such as project `docs/` folders or READMEs). |
| **JSoup Document Reader** | Parsing and extracting text from `.html` files or web pages. |
| **Tika Document Reader** | All-in-one reader when users upload mixed formats (**PDF, DOC/DOCX, PPT/PPTX, HTML**, etc.). |

---

## 6. MCP (Model Context Protocol), Agents & Tools

Give AI models structured access to your services, APIs, and tools:

| Dependency | When to use it |
|---|---|
| **Model Context Protocol Server** | Expose your Spring Boot service's functions/data as **MCP tools** so AI clients (Claude, VS Code, Cursor, or another AI service) can call them. |
| **Model Context Protocol Client** | Let your Spring Boot AI app connect to external **MCP servers** and invoke their tools. |
| **Model Context Protocol Security [Experimental]** | Secure your MCP server/client with **OAuth2 Authorization Server** (integrates with `iam-service`). |
| **Tool Search Advisor** | When your AI has **many tools** (dozens/hundreds) — dynamically discovers only the relevant tools via a search index instead of putting all tools into the prompt. |
| **Spring AI Agent [Experimental]** | High-level abstraction for building autonomous multi-step AI agents in Spring AI. |

---

## 7. Specialized AI / Optimization (Non-LLM AI)

| Dependency | When to use it |
|---|---|
| **System One** | Fast decision/classification models that return category probabilities (not a generative LLM). |
| **Timefold Solver** | Mathematical optimization & scheduling problems (e.g., employee shift scheduling, delivery route optimization, classroom timetabling). |

---

## Quick Starter Combo (Typical Spring Boot AI Copilot / RAG Service)

In practice, you only need **3–5** of these dependencies:

1. **1 LLM Provider:** `OpenAI`, `Google GenAI`, or `Ollama`
2. **1 Vector Database (for RAG):** `PGvector Vector Database` *(best fit if you already use PostgreSQL)*
3. **1 Chat Memory Repository:** `JDBC Chat Memory Repository` or `Redis Chat Memory Repository`
4. **1 Document Reader (if ingesting files):** `Tika Document Reader` or `Markdown Document Reader`
5. **Optional Tools / Integration:** `Model Context Protocol Client` / `Model Context Protocol Server`
