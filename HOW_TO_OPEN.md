# How to open The Dark Algorithm (Pulse)

Pulse runs on your own computer. There is no public website yet, so the links below work **only on the machine where Pulse is
running**, and only while it is running.

## The links

| Open this | Link | What you'll see |
|---|---|---|
| **Website** | http://localhost:3000 | Home page with Tech, Football and the Harvey chatbot |
| Tech section | http://localhost:3000/tech | Articles and official company blogs |
| Football section | http://localhost:3000/football | Football articles |
| Admin | http://localhost:3000/admin | Write and publish posts (user `admin`, the password you choose below) |
| API gateway | http://localhost:8080/api/v1/posts?limit=5 | The raw API behind the website |
| API docs | http://localhost:8081/swagger-ui.html | Every content-service endpoint, ready to try |
| Kafka UI | http://localhost:8085 | Topics and messages |
| RabbitMQ | http://localhost:15672 | Queues (user `pulse`, password `RABBITMQ_PASSWORD` in `Blog_007/.env`) |
| Grafana (optional) | http://localhost:3300 | Dashboards, if you start monitoring |

## What you need first

Java 25, Node.js 24, Git, [Docker Desktop](https://www.docker.com/products/docker-desktop) with about 8 GB of memory, and 15 GB of free
disk. The commands are for macOS or Linux. Never installed these? Follow
[the step-by-step guide](Blog_007/docs/LOCAL_SETUP.md), which shows the expected output of every command.

## First time (about 45 minutes, mostly downloads)

```bash
git clone https://github.com/Ankur42177/The-Dark-Algorithm.git
cd The-Dark-Algorithm/Blog_007

./scripts/create-env.sh        # creates the settings files with random passwords
./scripts/gen-jwt-keys.sh      # creates the login signing keys
./scripts/hash-password.sh     # asks you to choose the admin password (12+ characters)

docker compose -f infra/docker-compose.yml --env-file .env --profile core --profile msg up -d
./mvnw -DskipTests package     # builds the four Java services
```

Then start each part in its **own terminal window**, in this order, each from the `Blog_007` folder:

```bash
# 1. Posts, admin, newsletter
cd services/content-service && java -jar target/content-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=dev

# 2. News feeds ("Around the web")
cd services/ingestion-service && java -jar target/ingestion-service-0.1.0-SNAPSHOT.jar

# 3. Harvey, the chatbot (optional)
cd services/assistant-service && java -jar target/assistant-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=api,embedder

# 4. API gateway: start it last
cd services/api-gateway && java -jar target/api-gateway-0.1.0-SNAPSHOT.jar

# 5. Website: wait until the gateway is up, because the build reads posts through it
cd web && npm ci && npm run build && npm run start
```

Open **http://localhost:3000**.

**Harvey's answers** come from a model on your machine. Install [Ollama](https://ollama.com), then run
`ollama pull qwen3:4b-instruct` and `ollama pull nomic-embed-text`. Without it, Harvey falls back to showing search results.

**Monitoring** (optional): add `--profile obs` to the `docker compose` command and open Grafana. Details are in
[infra/observability](Blog_007/infra/observability/README.md).

## Is it working?

```bash
curl localhost:9081/actuator/health     # content-service: {"status":"UP"...}
curl localhost:9080/actuator/health     # gateway
```

## Next time

Start Docker Desktop, run the same `docker compose … up -d`, start the parts in the same order, and use only `npm run start` for the website.

## Stop it

Press `Ctrl+C` in each terminal, then run this in `Blog_007`. Your posts are kept:

```bash
docker compose -f infra/docker-compose.yml --env-file .env --profile core --profile msg stop
```

## If it doesn't open

| Problem | Fix |
|---|---|
| The browser says "can't connect" | That part isn't running. Check its terminal window |
| `Port 8080 was already in use` | Start the gateway with `--server.port=8090`, set both API URLs in `web/.env.local` to `http://localhost:8090`, then rebuild the website |
| "No posts yet" on the website | The gateway wasn't running during `npm run build`. Start it, then build again |
| `Cannot connect to the Docker daemon` | Open Docker Desktop and wait about 30 seconds |
| `password authentication failed` | `.env` was recreated after the databases were first started. Restore the old `.env`, or reset the data with `down -v` (this deletes your posts) |

More fixes: [LOCAL_SETUP.md, step 12](Blog_007/docs/LOCAL_SETUP.md).

---
Designed and developed by Ankur Kumar · © 2026 Ravenclaw_007 LLC
