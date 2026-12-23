# Prairie Star ingest-and-merge service

Ingests member and claims exports and merges them into one golden record per person. All data here is synthetic.

Work in progress. See [PLAN.md](PLAN.md) for the rules and the order of work.

## Run it

Needs Java 21 and Postgres 17.

```bash
docker run -d --name prairie-pg -p 127.0.0.1:5432:5432 -e POSTGRES_HOST_AUTH_METHOD=trust -e POSTGRES_DB=prairie postgres:17
docker exec prairie-pg createdb -U postgres prairie_test
./mvnw test
API_TOKENS="$(openssl rand -hex 24):prairie-star:admin" ./mvnw spring-boot:run
```

`API_TOKENS` is a comma-separated list of `token:tenant:role`, where role is `admin` or `reader`.
