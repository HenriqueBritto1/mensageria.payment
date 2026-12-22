# Mensageria Payment Gateway

Sistema de mensageria para processamento de pagamentos construído com Spring Boot, desenhado para receber transações via API e processá-las assincronamente através do RabbitMQ. Atualmente, o processamento de pagamento está integrado com a API do Mercado Pago.

## 🏗️ Arquitetura e Módulos

O projeto adota uma arquitetura modularizada utilizando o Maven, dividido em 3 módulos principais:

- **mensageria.api**: Serviço RESTful responsável por receber as requisições de pagamento, salvar na base de dados com status inicial e publicar a mensagem na fila do RabbitMQ. Também fornece endpoints para consulta, cancelamento e reembolso.
- **mensageria.processor**: Worker assíncrono que consome as mensagens da fila do RabbitMQ e realiza o processamento real da transação junto à API de pagamento externa (Mercado Pago).
- **mensageria.commons**: Biblioteca compartilhada que contém DTOs, Enums, Exceptions e outras classes comuns usadas tanto pela API quanto pelo Processor.

## 💻 Tecnologias Utilizadas

- **Java 21**
- **Spring Boot 4.x**
  - Spring Web MVC
  - Spring Data JPA
  - Spring Security
  - Spring AMQP (RabbitMQ)
- **PostgreSQL**: Banco de dados relacional.
- **RabbitMQ**: Message broker para processamento assíncrono.
- **Docker & Docker Compose**: Orquestração e conteinerização de serviços.
- **Lombok**: Para redução de boilerplate.
- **Swagger/OpenAPI (Springdoc)**: Para documentação da API.

## 🚀 Como utilizar a aplicação

### 1. Pré-requisitos

Para rodar a aplicação via Docker, você precisará ter instalado em sua máquina:
- [Docker](https://docs.docker.com/get-docker/)
- [Docker Compose](https://docs.docker.com/compose/install/)

### 2. Variáveis de Ambiente

Crie um arquivo `.env` na raiz do projeto (mesmo nível que o `docker-compose.yml`) baseado no arquivo `.env.example`:

```env
RABBITMQ_USER=seu-user
RABBITMQ_PASSWORD=sua-senha

DB_USERNAME=seu-user-banco-de-dados
DB_PASSWORD=sua-senha-banco-de-dados

MERCADO_PAGO_API_KEY=sua-api-key
MERCADO_PAGO_TOKEN=seu-token-mercado-pago
```

### 3. Subindo a infraestrutura

Com o Docker em execução, utilize o docker-compose para construir as imagens e subir os containers (Banco de Dados, RabbitMQ, API e Processor):

```bash
docker-compose up -d --build
```
Os seguintes serviços estarão disponíveis:
- **API**: `http://localhost:8080`
- **PostgreSQL**: `localhost:5000` (mapeado externamente no docker-compose)
- **RabbitMQ Management**: `http://localhost:15672`

## 🔐 Autenticação da API

Para realizar requisições nos endpoints da API, é obrigatório autenticar-se fornecendo uma API Key. O projeto utiliza o Spring Security com um filtro para validar as requisições.

A validação é feita checando o Header da requisição:
```http
X-Api-Key: <SUA_API_KEY>
```

**⚠️ Importante sobre a base de dados:**
Para que uma requisição seja aceita, a *api_key* fornecida no Header deve estar cadastrada no banco de dados na tabela `api_clients` com o campo `ativo` setado para `true`. Você pode popular a base diretamente para fins de teste.

```sql
INSERT INTO api_clients (nome, api_key, ativo, data_criacao) 
VALUES ('Meu Cliente', 'SUA_API_KEY_AQUI', true, CURRENT_TIMESTAMP);
```

## 🔁 Idempotência

Os endpoints que alteram estado (`POST /api/payment`, `DELETE /api/payment/{transactionId}` e `POST /api/payment/refund/{transactionId}`) exigem o header:
```http
X-Idempotency-Key: <CHAVE_UNICA_DA_OPERACAO>
```

- A chave é escopada por loja (`api_clients.id`), possui no máximo 255 caracteres e expira em 24 horas.
- Reenviar a mesma chave com o mesmo payload retorna a resposta original (com o header `X-Idempotency-Replayed: true`), sem reprocessar.
- Respostas `5xx` não são armazenadas: a chave é liberada para nova tentativa.

| Situação | Status |
|---|---|
| Header ausente ou inválido | 400 |
| Mesma chave ainda em processamento | 409 |
| Mesma chave com payload diferente | 422 |

Respostas `409` de status do pagamento (ver abaixo) também ficam gravadas na chave. Para tentar a operação de novo depois de um `409`, envie uma **chave nova**.

## ⏳ Fluxo assíncrono

Criar, cancelar e reembolsar são assíncronos. A API valida, grava, publica a mensagem no RabbitMQ e responde `202 Accepted` na hora, sem esperar o Mercado Pago:

```json
{ "id": "<transactionId>", "status": "PENDING", "message": "Enviado para processamento" }
```

O resultado é descoberto consultando `GET /api/payment/{transactionId}` (polling):

| Operação | Status logo após o 202 | Sucesso | Falha |
|---|---|---|---|
| Criar | `PENDING` | `PROCESSING` (e depois o status do Mercado Pago) | `FAILED`, com `rejectedReason` |
| Cancelar | `CANCEL_REQUESTED` | `CANCELED` | volta ao status anterior, com `rejectedReason` |
| Reembolsar | `REFUND_REQUESTED` | `REFUNDED` | volta ao status anterior, com `rejectedReason` |

Regras de cancelar e reembolsar, verificadas antes do 202:

| Situação | Status |
|---|---|
| Pagamento inexistente ou de outra loja | 404 |
| Pagamento ainda `PENDING`, já `CANCELED`/`REFUNDED`/`FAILED`/`EXPIRED`, ou com cancelamento/reembolso em andamento | 409 |
| Fila indisponível (nada é alterado; pode tentar de novo com a mesma chave de idempotência) | 503 |

Nos demais status a decisão é do Mercado Pago: se ele recusar, a falha aparece no `GET` em `rejectedReason`.

No processor, erros definitivos do Mercado Pago (400, 401, 403, 404, 409, 422) são gravados e a mensagem é confirmada, sem retry. Erros passageiros (rede, 423, 429, 5xx) têm 3 novas tentativas; ao esgotar, a falha é gravada e a mensagem vai para a DLQ. As tabelas `payment_request` e `payment` se ligam pelo `correlation_id`, que também identifica o pagamento nas mensagens.

**Limitações conhecidas:** o `callbackUrl` ainda não é chamado (sem webhook); se a API cair entre gravar e publicar, o registro fica `PENDING` sem mensagem na fila (não há outbox nem rotina de reconciliação).

**⚠️ Banco já existente:** os status `CANCEL_REQUESTED` e `REFUND_REQUESTED` são novos. Se a tabela `payment_request` foi criada pelo Hibernate antes desta versão, a constraint de valores permitidos da coluna `status` não é atualizada pelo `ddl-auto: update` e precisa ser removida:

```sql
ALTER TABLE payment_request DROP CONSTRAINT IF EXISTS payment_request_status_check;
```

## 📡 Endpoints Disponíveis

A documentação interativa (Swagger) pode ser acessada em `http://localhost:8080/swagger-ui/index.html` ou `/v3/api-docs` (esses caminhos são liberados sem autenticação).

### 1. Realizar pagamento
**POST** `/api/payment`
Valida o pagamento, grava na base e envia para a fila do RabbitMQ.
**Retorna:** 202 ACCEPTED

### 2. Consultar pagamento
**GET** `/api/payment/{transactionId}`
Devolve as informações do pagamento com o status atual, consultando o Mercado Pago quando a order já existe.
**Retorna:** 200 OK

### 3. Cancelar pagamento
**DELETE** `/api/payment/{transactionId}`
Solicita o cancelamento da ordem de pagamento.
**Retorna:** 202 ACCEPTED

### 4. Reembolsar pagamento
**POST** `/api/payment/refund/{transactionId}`
Solicita o reembolso total da transação.
**Retorna:** 202 ACCEPTED