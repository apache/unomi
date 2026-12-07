<!--
  ~ Licensed to the Apache Software Foundation (ASF) under one or more
  ~ contributor license agreements.  See the NOTICE file distributed with
  ~ this work for additional information regarding copyright ownership.
  ~ The ASF licenses this file to You under the Apache License, Version 2.0
  ~ (the "License"); you may not use this file except in compliance with
  ~ the License.  You may obtain a copy of the License at
  ~
  ~      http://www.apache.org/licenses/LICENSE-2.0
  ~
  ~ Unless required by applicable law or agreed to in writing, software
  ~ distributed under the License is distributed on an "AS IS" BASIS,
  ~ WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
  ~ See the License for the specific language governing permissions and
  ~ limitations under the License.
  -->
  
# Building Docker image

You must build the docker image provided in this directory by using the following command:

```
mvn clean install
```

This project will also generate Docker standalone project files in `target/filtered-docker` as well as position the
required Unomi tarball.

# Using Unomi Docker Image

## Launching docker-compose using Maven project

Unomi requires a search engine (ElasticSearch or OpenSearch) so it is recommended to run Unomi and the search engine using docker-compose.

Set admin and health passwords first (required; no known defaults are shipped):

```
export UNOMI_ROOT_PASSWORD='choose-a-strong-password'
export UNOMI_HEALTHCHECK_PASSWORD='choose-a-strong-health-password'
mvn docker:start
```

You will need to wait while Docker builds the containers and they boot up (the search engine will take a minute or two). Once they are 
up you can check that the Unomi services are available by visiting http://localhost:8181 in a web browser.

## Manually launching Search Engine & Unomi docker images

If you want to run it without docker-compose you should then make sure you setup the following environments properly.

Elasticsearch persistence supports Elasticsearch 9. OpenSearch persistence supports OpenSearch 3. The commands below use one release of each major version. The Java clients do not have to use the same version number as these images.

For ElasticSearch:

```bash
docker pull docker.elastic.co/elasticsearch/elasticsearch:9.4.3
docker network create unomi
docker run -d --name elasticsearch --net unomi -p 9200:9200 -p 9300:9300 \
    -e "discovery.type=single-node" \
    -e "xpack.security.enabled=false" \
    -e "cluster.name=contextElasticSearch" \
    docker.elastic.co/elasticsearch/elasticsearch:9.4.3
```

For OpenSearch:

```bash
docker pull opensearchproject/opensearch:3.7.0
docker network create unomi
export OPENSEARCH_ADMIN_PASSWORD=enter_your_custom_admin_password_here
docker run -d --name opensearch --net unomi -p 9200:9200 -p 9300:9300 \
    -e "discovery.type=single-node" \
    -e OPENSEARCH_INITIAL_ADMIN_PASSWORD=${OPENSEARCH_ADMIN_PASSWORD} \
    opensearchproject/opensearch:3.7.0
```
    
For Unomi (with ElasticSearch):

```bash
docker pull apache/unomi:4.0.0
docker run -d --name unomi --net unomi -p 8181:8181 -p 9443:9443 -p 8102:8102 \
    -e UNOMI_AUTO_START=true \
    -e UNOMI_ROOT_PASSWORD='choose-a-strong-password' \
    -e UNOMI_HEALTHCHECK_PASSWORD='choose-a-strong-health-password' \
    -e UNOMI_ELASTICSEARCH_ADDRESSES=elasticsearch:9200 \
    apache/unomi:4.0.0
```

`UNOMI_AUTO_START=true` is required for the published `4.0.0` image. Images built after the entrypoint default change start the features when the variable is unset, but setting it keeps both images on the same path.

For Unomi (with OpenSearch):

```bash
docker pull apache/unomi:4.0.0
docker run -d --name unomi --net unomi -p 8181:8181 -p 9443:9443 -p 8102:8102 \
    -e UNOMI_AUTO_START=true \
    -e UNOMI_ROOT_PASSWORD='choose-a-strong-password' \
    -e UNOMI_HEALTHCHECK_PASSWORD='choose-a-strong-health-password' \
    -e UNOMI_DISTRIBUTION=unomi-distribution-opensearch \
    -e UNOMI_OPENSEARCH_ADDRESSES=opensearch:9200 \
    -e UNOMI_OPENSEARCH_USERNAME=admin \
    -e UNOMI_OPENSEARCH_PASSWORD=${OPENSEARCH_ADMIN_PASSWORD} \
    -e UNOMI_OPENSEARCH_SSL_ENABLE=true \
    -e UNOMI_OPENSEARCH_SSL_TRUST_ALL_CERTIFICATES=true \
    apache/unomi:4.0.0
```

## Using a search engine installed on the host

For ElasticSearch:

```bash
docker run -d --name unomi -p 8181:8181 -p 9443:9443 -p 8102:8102 \
    -e UNOMI_AUTO_START=true \
    -e UNOMI_ROOT_PASSWORD='choose-a-strong-password' \
    -e UNOMI_HEALTHCHECK_PASSWORD='choose-a-strong-health-password' \
    -e UNOMI_ELASTICSEARCH_ADDRESSES=host.docker.internal:9200 \
    apache/unomi:4.0.0
```

For OpenSearch:

```bash
docker run -d --name unomi -p 8181:8181 -p 9443:9443 -p 8102:8102 \
    -e UNOMI_AUTO_START=true \
    -e UNOMI_ROOT_PASSWORD='choose-a-strong-password' \
    -e UNOMI_HEALTHCHECK_PASSWORD='choose-a-strong-health-password' \
    -e UNOMI_DISTRIBUTION=unomi-distribution-opensearch \
    -e UNOMI_OPENSEARCH_ADDRESSES=host.docker.internal:9200 \
    -e UNOMI_OPENSEARCH_USERNAME=admin \
    -e UNOMI_OPENSEARCH_PASSWORD=${OPENSEARCH_ADMIN_PASSWORD} \
    -e UNOMI_OPENSEARCH_SSL_ENABLE=true \
    -e UNOMI_OPENSEARCH_SSL_TRUST_ALL_CERTIFICATES=true \
    apache/unomi:4.0.0
```

Docker Desktop resolves `host.docker.internal` on its own. Docker Engine on Linux needs the host added explicitly: `--add-host=host.docker.internal:host-gateway`.

## Environment Variables

### Common Variables
- `UNOMI_ROOT_PASSWORD`: Required admin (`karaf`) password — no known default
- `UNOMI_HEALTHCHECK_PASSWORD`: Required health-check (`health`) password — no known default
- `UNOMI_HEALTHCHECK_ENABLED`: Register `/health/check` (`true` by default). `false` turns the endpoint off; authentication cannot be disabled
- `UNOMI_HEALTHCHECK_PROVIDERS`: Comma-separated provider list (defaults come from the cfg for Elasticsearch or OpenSearch)
- `UNOMI_HEALTHCHECK_TIMEOUT`: Per-provider timeout in milliseconds (default `400`, range 1–60000)
- `UNOMI_CLUSTER_NODEID`: Optional node id, unique per container. When unset, Unomi generates one on the first start and stores it inside the container; set this variable to keep the same id when the container is recreated
- `UNOMI_CLUSTER_NODENAME`: Optional user friendly node name (defaults to the container host name); it is the prefix of a generated id
- `UNOMI_AUTO_START`: Boolean to specify if unomi auto start with karaf (defaults to `true`)
- `UNOMI_DISTRIBUTION`: Specifies the Unomi Distribution Feature to use (`unomi-distribution-elasticsearch` or `unomi-distribution-opensearch`, defaults to `unomi-distribution-elasticsearch`)

### Website origins and visitor cookie
- `UNOMI_PUBLIC_CORS_ALLOWED_ORIGINS`: Comma-separated website origins (`https://www.example.com`) that may use the visitor cookie with every tenant's key (default: none)
- `UNOMI_PUBLIC_CORS_TENANT_ORIGINS`: Whether each tenant may list its own websites in its `publicCorsAllowedOrigins` property (default: `true`; only `false` turns it off)
- `UNOMI_PUBLIC_CORS_MATCH_REFERER`: Recognise a listed website that embeds `context.js` with a `<script>` tag by its `Referer` (default: `false`)
- `UNOMI_PROFILE_COOKIE_SAMESITE`: `Lax` (default), `Strict` or `None`; `None` needs HTTPS

See "Websites on other origins" in the manual's configuration chapter.

### Authentication and API keys
- `UNOMI_REST_AUTHENTICATION_DEFAULTTENANTID`: Tenant used when a JAAS admin request has no `X-Unomi-Tenant-Id` header (default: `default`). Not used by single-tenant compatibility mode yet, which always runs REST requests on `default`
- `UNOMI_TENANT_APIKEY_REFRESH_INTERVAL`: How often, in milliseconds, each node reloads its list of API keys to pick up keys created on other nodes (default: `30000`)
- `UNOMI_TENANT_APIKEY_MISS_REFRESH_INTERVAL`: Minimum time, in milliseconds, between reloads triggered by unknown keys (default: `5000`)

Revoked, replaced and expired keys are refused at once on every node whatever these are set to. See "When a key change takes effect" in the manual's multi-tenancy chapter.

### ElasticSearch-specific Variables
- `UNOMI_ELASTICSEARCH_ADDRESSES`: ElasticSearch host:port (default: localhost:9200)
- `UNOMI_ELASTICSEARCH_USERNAME`: Optional username for ElasticSearch
- `UNOMI_ELASTICSEARCH_PASSWORD`: Optional password for ElasticSearch
- `UNOMI_ELASTICSEARCH_SSL_ENABLE`: Enable SSL for ElasticSearch connection (default: false)

### OpenSearch-specific Variables
- `UNOMI_OPENSEARCH_ADDRESSES`: OpenSearch host:port (default: localhost:9200)
- `UNOMI_OPENSEARCH_PASSWORD`: Required admin password for OpenSearch (SSL and authentication are mandatory)



## First steps after startup (Unomi 4.0+)

Multi-tenancy requires a tenant before client endpoints such as `/cxs/context.json` accept traffic:

```bash
curl -X POST http://localhost:8181/cxs/tenants \
  --user "karaf:${UNOMI_ROOT_PASSWORD}" \
  -H "Content-Type: application/json" \
  -d '{"requestedId":"default","properties":{"name":"Default Tenant"}}'
```

Creating a tenant returns masked keys only. Regenerate the keys and save `plainTextKey` from those responses:

```bash
curl -X POST "http://localhost:8181/cxs/tenants/default/apikeys?type=PUBLIC" --user "karaf:${UNOMI_ROOT_PASSWORD}"
curl -X POST "http://localhost:8181/cxs/tenants/default/apikeys?type=PRIVATE" --user "karaf:${UNOMI_ROOT_PASSWORD}"
```

Use the public `plainTextKey` in the `X-Unomi-Api-Key` header for public endpoints.

See the [Multi-tenancy](https://github.com/apache/unomi/blob/master/manual/src/main/asciidoc/multitenancy.adoc) chapter in the manual for details.

# Using docker build tools

If you want to rebuild the images or use docker compose directly, you must still first use `mvn clean install` to generate
the filtered project in `target/filtered-docker`.

From the `docker` module directory, with `UNOMI_ROOT_PASSWORD` and `UNOMI_HEALTHCHECK_PASSWORD` exported:

```bash
docker compose -f target/filtered-docker/docker-compose-es.yml up
```

The OpenSearch file also needs `OPENSEARCH_INITIAL_ADMIN_PASSWORD` (OpenSearch rejects `admin`):

```bash
export OPENSEARCH_INITIAL_ADMIN_PASSWORD='MyStrongPassw0rd!'
docker compose -f target/filtered-docker/docker-compose-os.yml up
```
