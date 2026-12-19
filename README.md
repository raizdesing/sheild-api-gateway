# Shield Mutual Insurance — API Gateway Deployment on AWS EC2

This guide deploys the existing Java 21 Spring Boot API Gateway Docker image from Amazon Elastic Container Registry (ECR) to Amazon EC2, verifies its operation, and tests the Spring Boot Actuator health endpoint with Postman.

The CI pipeline (GitHub Actions, Maven, SonarCloud and Trivy) has already built and published an image. These instructions cover the subsequent deployment, not the CI configuration.

## 1. Deployment architecture

```mermaid
flowchart TD
    CI["GitHub Actions: Maven, SonarCloud, Docker, Trivy"] -->|Push image| ECR["Amazon ECR: sheild-api-gateway"]
    ECR -->|Authenticate and pull| GW
    PC["Local computer / Postman"] -->|HTTP 8080| GW
    subgraph VPC["shield-central-vpc · 10.0.0.0/16"]
        subgraph PUB["Public subnet"]
            GW["Gateway EC2 · 10.0.4.240<br/>Docker: api-gateway · TCP 8080"]
        end
        subgraph PRIV["Private subnet"]
            EU["Eureka EC2 · 10.0.131.36<br/>TCP 8761"]
        end
        GW -->|Registry lookup and registration| EU
    end
    GW -->|Future private service traffic| MS["Microservices in other AWS accounts"]
```

Eureka provides service-discovery information; API requests are forwarded by the Gateway to the selected microservice, not through Eureka.

### Environment details

| Setting | Value |
| --- | --- |
| AWS region | `ap-southeast-2` (Sydney) |
| AWS account ID | `183255891999` |
| ECR registry | `183255891999.dkr.ecr.ap-southeast-2.amazonaws.com` |
| ECR repository | `sheild-api-gateway` (exact existing spelling) |
| Observed deployed image tag | `bdcdbe4a921788b65cd6570996ffbef04f7db3ba` |
| EC2 name | `shield-api-gateway-ec2` |
| EC2 OS | Amazon Linux 2023 |
| Observed SSH username | `API-Gateway` |
| Gateway private IPv4 | `10.0.4.240` |
| Gateway HTTP port | `8080` |
| Docker container name | `api-gateway` |
| Central VPC | `shield-central-vpc`, `10.0.0.0/16` |
| Eureka private IPv4 | `10.0.131.36` |
| Eureka HTTP port | `8761` |
| Eureka discovery URL | `http://10.0.131.36:8761/eureka/` |

**Note:** Check the current Gateway public IPv4 address in EC2 before every external test. A public address may change after an instance stop/start. The private addresses above are from our implementation; verify them if instances are replaced. This guide assumes ECR and Gateway EC2 are in the same AWS account.

## 2. Configure the EC2 IAM role

1. Open AWS Console → **IAM → Roles**.
2. Select the EC2 role already created for the central infrastructure (if available).
3. Under Permissions, attach the AWS-managed policy `AmazonEC2ContainerRegistryPullOnly` if it is not already present.
4. Keep `AmazonSSMManagedInstanceCore` if Session Manager is used for administration.
5. If no suitable role exists, create one using the EC2 trusted use case and select the required managed policies in the console. No custom JSON policy is needed for this walkthrough.
6. Open **EC2 → Instances → shield-api-gateway-ec2**.
7. Select **Actions → Security → Modify IAM role**.
8. Select the appropriate existing role and choose **Update IAM role**.

| Managed policy | Purpose |
| --- | --- |
| `AmazonEC2ContainerRegistryPullOnly` | Authenticate to ECR and pull images |
| `AmazonSSMManagedInstanceCore` | Optional Session Manager access (also needs SSM connectivity) |

Do not replace other permissions required by an existing instance role, and do not copy long-lived AWS access keys to EC2. For production, consider narrowing repository permissions to the required image repository.

## 3. Connect to the Gateway EC2 and check prerequisites

Use your existing SSH connection or AWS Systems Manager Session Manager.

Example from Windows PowerShell (replace the key path and public IP):

```powershell
ssh -i "shield-central-key.pem" API-Gateway@YOUR_GATEWAY_PUBLIC_IP
```

Use the actual login name on your instance. The standard Amazon Linux login name is `ec2-user`; our latest terminal showed `API-Gateway`.

**All Bash commands in the following deployment sections run inside the Gateway EC2 SSH session**, unless otherwise indicated.

```bash
whoami
hostname
docker --version
aws --version
```

If Docker is not installed on Amazon Linux 2023:

```bash
sudo dnf install -y docker
```

Start Docker and enable it after reboot:

```bash
sudo systemctl enable --now docker
sudo systemctl is-active docker
sudo docker ps
```

Docker was already installed on our Gateway EC2. Use `sudo docker` consistently to avoid Docker socket permission errors and to use the same Docker credential store.

Confirm the AWS identity:

```bash
aws sts get-caller-identity
```

Expected: account `183255891999` and an appropriate assumed EC2 IAM role. If the AWS CLI is missing, install AWS CLI v2 using the official AWS installation instructions for the host architecture (see References).

No Java, Maven or application source installation is needed on EC2, because these are packaged into the Docker image as required.

## 4. Identify the ECR image

Open AWS Console → **Amazon ECR → Private repositories → sheild-api-gateway → Images**.

Our GitHub Actions workflow tags images with the Git commit SHA. Select a successfully built and scanned image, then copy its full tag.

Use the observed successful deployment tag for reproduction, or replace it with the tag of the newer approved image:

```bash
REGISTRY=183255891999.dkr.ecr.ap-southeast-2.amazonaws.com
REPOSITORY=sheild-api-gateway
TAG=bdcdbe4a921788b65cd6570996ffbef04f7db3ba
IMAGE="$REGISTRY/$REPOSITORY:$TAG"

echo "$IMAGE"
```

Expected image URI:

```text
183255891999.dkr.ecr.ap-southeast-2.amazonaws.com/sheild-api-gateway:bdcdbe4a921788b65cd6570996ffbef04f7db3ba
```

The image tag is an actual tag from our deployment, not necessarily the newest available image. Do not use `latest` unless that specific tag exists. These shell variables last only for the current SSH shell; set them again if you reconnect.

## 5. Authenticate Docker to Amazon ECR

```bash
aws ecr get-login-password --region ap-southeast-2 \
  | sudo docker login --username AWS --password-stdin "$REGISTRY"
```

Expected:

```text
Login Succeeded
```

The EC2 role provides AWS credentials. The ECR login token is temporary (valid for 12 hours); authenticate again before another pull when necessary.

If the command fails, check the EC2 role, correct region and outbound HTTPS connectivity to ECR and its image layer storage. No inbound EC2 port needs to be opened for pulling images.

## 6. Pull the Docker image onto EC2

```bash
sudo docker pull "$IMAGE"
sudo docker images
```

The image should now appear in the local Docker image list.

## 7. Check Eureka availability (optional at this stage)

Our Eureka EC2 has the private address `10.0.131.36`. Test it from the Gateway EC2:

```bash
curl -i --connect-timeout 5 --max-time 10 http://10.0.131.36:8761/
```

When this deployment was initially tested, Eureka was not installed or running. A connection-refused response was therefore expected. You may still deploy the Gateway and verify its startup independently.

Once Eureka is running, its security group must accept TCP 8761 from the Gateway security group. Do not assign Eureka a public IP merely for this test.

## 8. Run the API Gateway Docker container

Check for an existing container first:

```bash
sudo docker ps -a
```

If `api-gateway` already exists, do not run a duplicate. Use the existing container or follow the update procedure in Section 13 if replacing it.

For the initial deployment:

```bash
sudo docker run -d \
  --name api-gateway \
  --restart unless-stopped \
  -p 8080:8080 \
  -e SERVER_PORT=8080 \
  -e 'SPRING_APPLICATION_JSON={"eureka":{"client":{"serviceUrl":{"defaultZone":"http://10.0.131.36:8761/eureka/"}}}}' \
  "$IMAGE"
```

| Option | Purpose |
| --- | --- |
| `-d` | Runs in the background |
| `--name api-gateway` | Assigns a consistent container name |
| `--restart unless-stopped` | Restarts after Docker/EC2 restarts unless intentionally stopped |
| `-p 8080:8080` | Maps EC2 host port 8080 to container port 8080 |
| `-e SERVER_PORT=8080` | Sets the Spring Boot HTTP port |
| `SPRING_APPLICATION_JSON` | Supplies Eureka's private endpoint at runtime without rebuilding the image |
| `"$IMAGE"` | Uses the selected ECR image |

Docker publishes port 8080 on the host; the EC2 security group controls which external clients can access it.

The Gateway remains running when you close SSH or shut down your own computer. You do not need to open another terminal or execute Java manually.

## 9. Verify startup and internal HTTP connectivity

### 9.1 Check container status

```bash
sudo docker ps
```

In our actual deployment, the container showed:

```text
NAMES        STATUS         PORTS
api-gateway  Up 5 minutes   0.0.0.0:8080->8080/tcp, :::8080->8080/tcp
```

Observed container ID: `e8eea4d5ebf1`.

### 9.2 Check Spring Boot startup

```bash
sudo docker logs --tail 100 api-gateway
```

To view live logs:

```bash
sudo docker logs -f api-gateway
```

Press **Ctrl+C** to exit the log viewer; this does not stop the Docker container.

Filter for startup confirmation:

```bash
sudo docker logs api-gateway 2>&1 | grep -E "Netty started|Started ApiGatewayApplication"
```

Observed result (2026-12-19, UTC log timestamps):

```text
Netty started on port 8080 (http)
Started ApiGatewayApplication in 7.762 seconds
```

### 9.3 Test the Gateway from inside EC2

```bash
curl -i --max-time 5 http://localhost:8080/
```

Observed response:

```http
HTTP/1.1 404 Not Found
Content-Type: application/json
Content-Length: 109

{"timestamp":"2026-12-19T14:32:28.184Z","path":"/","status":404,"error":"Not Found","requestId":"e9619e62-1"}
```

This is a successful basic connectivity test: the Spring Boot Gateway received and answered the HTTP request. The root path `/` does not have a configured handler. A 404 does not mean the Gateway failed to start, nor does it prove that its microservice routes work.

## 10. Confirm security groups before external testing

Check the existing security groups in **EC2 → Instances → Security → Security groups**.

### API Gateway security group (sg-api-gateway)

| Direction | Type | Protocol | Port | Source / destination |
| --- | --- | --- | --- | --- |
| Inbound | SSH (if used) | TCP | 22 | Your trusted public IP /32 |
| Inbound | Custom TCP | TCP | 8080 | Your trusted public IP /32, for this lab test |
| Outbound | Custom TCP | TCP | 8761 | Eureka security group or its private IP, if outbound is restricted |
| Outbound | HTTPS | TCP | 443 | Required AWS endpoints / internet egress for ECR and SSM |

For the outbound rules, the existing default allow-all rule is sufficient for this lab. If tightening it, also account for DNS, required AWS endpoints and any future microservice application ports.

To add the test rule, choose **Edit inbound rules → Add rule → Custom TCP → 8080 → Source: My IP → Save rules**. Do not open SSH or the Actuator endpoint to all internet addresses.

### Eureka security group (sg-eureka)

| Direction | Type | Protocol | Port | Source |
| --- | --- | --- | --- | --- |
| Inbound | SSH (if used) | TCP | 22 | Gateway security group |
| Inbound | Custom TCP | TCP | 8761 | Gateway security group |

For later cross-account services, configure the private VPC routes and permit only the required service sources and ports.

## 11. Test the Gateway from Windows using Postman

1. Obtain the **current Public IPv4 address** of `shield-api-gateway-ec2` from AWS Console.
2. Open Postman and create a new HTTP request.
3. Select **GET**.
4. Enter `http://YOUR_GATEWAY_PUBLIC_IP:8080/`.
5. Select **No Auth** if your application has no authentication configured; otherwise use the configured credentials.
6. Leave Body empty and click **Send**.

| Postman property | Value |
| --- | --- |
| Method | GET |
| URL | `http://YOUR_GATEWAY_PUBLIC_IP:8080/` |
| Expected response for current Gateway | HTTP 404 with JSON error |

Do not enter the Gateway's private IP on an ordinary internet-connected computer. A matching 404 response demonstrates external HTTP access to the Gateway.

Optional Windows CLI test:

```powershell
curl.exe -i --max-time 10 http://YOUR_GATEWAY_PUBLIC_IP:8080/
```

## 12. Test the Spring Boot Actuator health endpoint

The health endpoint is a better operational check than the root path. It describes health as reported by the application and its configured health indicators.

**Actuator is a Spring Boot feature inside the Gateway image, not a separate Docker image.** The current logs prove the Gateway started, but do not establish whether Actuator is installed or its health endpoint is exposed.

### 12.1 Test inside the Gateway EC2

```bash
curl -i --max-time 10 http://localhost:8080/actuator/health
```

### 12.2 Test via Postman

| Property | Value |
| --- | --- |
| Method | GET |
| URL | `http://YOUR_GATEWAY_PUBLIC_IP:8080/actuator/health` |
| Authorization | No Auth for the lab, if not otherwise configured |
| Body | None |

Click **Send**.

Example healthy response (illustrative, not yet verified on our deployed image):

```http
HTTP/1.1 200 OK
Content-Type: application/json

{"status":"UP"}
```

| Response | Meaning |
| --- | --- |
| 200 with `UP` | Reported application health is UP; not proof all routes work |
| 200 with another state (e.g. UNKNOWN) | Review health indicators and configuration |
| 503 with `DOWN` or `OUT_OF_SERVICE` | Application responds but reports a health problem; Eureka being offline may contribute |
| 404 | Check that Actuator is included, health is exposed and the path/management port are correct |
| 401/403 | Authentication or authorization is required; do not disable security to work around it |
| Timeout | Check EC2 security group, current public IP, routes and server status |
| Connection refused | Check Gateway process, Docker port mapping and listener |

### 12.3 If Actuator is missing

Only if the existing application does not include Actuator, add this dependency to the existing `<dependencies>` section of `api-gateway/pom.xml`:

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-actuator</artifactId>
</dependency>
```

The Spring Boot parent manages the dependency version.

In the existing `src/main/resources/application.yaml` or `application.yml`, merge the following settings (do not duplicate an existing `management:` section):

```yaml
management:
  endpoints:
    web:
      exposure:
        include: health
  endpoint:
    health:
      show-details: never
```

This limits HTTP Actuator exposure to health and avoids publishing detailed dependency information. Retain all other appropriate security settings. For production, prefer HTTPS and restrict management access.

Commit and push the changes to GitHub, let the CI pipeline build, scan and push a new approved image to ECR, and then deploy its new tag using Section 13. If Actuator already works, no rebuild is necessary.

### 12.4 Optional: Test privately through SSH port forwarding

If you prefer not to open inbound 8080 for your local computer, use your authorized SSH connection instead. In Windows PowerShell:

```powershell
ssh -N -L 127.0.0.1:18080:127.0.0.1:8080 -i "shield-central-key.pem" API-Gateway@YOUR_GATEWAY_PUBLIC_IP
```

Keep this terminal open while testing. In Postman, send GET to:

```text
http://127.0.0.1:18080/actuator/health
```

This uses the existing SSH connection; it does not require an additional public 8080 rule. Use the actual SSH username and key path. Close the tunnel with Ctrl+C.

## 13. Update the container when a new ECR image becomes available

The current pipeline publishes images to ECR; deployment is manual unless a separate deployment stage is implemented.

1. Set the variables from Section 4 using the **new** successful commit tag.
2. Authenticate to ECR again if needed.
3. Pull the new image before stopping the existing container.

```bash
sudo docker pull "$IMAGE"
```

Before replacement, record the running image for rollback:

```bash
sudo docker inspect --format '{{.Config.Image}}' api-gateway
```

If the new image pull succeeded and you are ready for a short interruption:

```bash
sudo docker stop api-gateway
sudo docker rm api-gateway
```

Re-run the complete `docker run` command in Section 8 with the new image reference. Repeat the tests in Sections 9–12.

If the new deployment fails, revert to the previously recorded approved tag (pull it again if needed), stop/remove the unsuccessful container, and use the original run configuration. Retain previous ECR tags and do not delete them casually. Removing a container does not delete the ECR image.

## 14. Troubleshooting and useful commands

| Problem | First check |
| --- | --- |
| Docker permission denied | Use `sudo docker` |
| Unable to locate AWS credentials | Check the IAM role attached to EC2 |
| ECR AccessDenied | Check region, registry/account and pull permissions |
| No basic auth credentials | Repeat ECR login with the same Docker user |
| Manifest unknown | Verify the selected ECR image tag |
| Container name already in use | `sudo docker ps -a`; start existing container or intentionally replace it |
| Port already allocated | `sudo ss -lntp | grep 8080`; identify the existing listener |
| Container exits/restarts | `sudo docker logs --tail 100 api-gateway` |
| Root path returns 404 | Expected if no root route is configured |
| Postman times out | Check inbound 8080 source, public IP and internet connectivity |
| Eureka connection refused | Deploy/start Eureka and publish its port 8761 |
| Unable to resolve service routes | Verify Eureka registrations and private service connectivity |

Common commands:

```bash
sudo docker ps
sudo docker ps -a
sudo docker images
sudo docker logs --tail 100 api-gateway
sudo docker logs -f api-gateway
sudo docker stats --no-stream
sudo docker stop api-gateway
sudo docker start api-gateway
sudo docker restart api-gateway
```

Use stop/start/restart only when needed; they affect the running service.

### Eureka warning observed during our initial deployment

```text
Connect to http://10.0.131.36:8761 failed: Connection refused (connect failed)
Cannot execute request on any known server
```

Eureka had not been deployed yet, but the Gateway process and HTTP endpoint were working independently. Once Eureka is deployed, its client retries should restore registry access without necessarily requiring a Gateway restart.

From the Gateway EC2:

```bash
ssh eureka
sudo docker ps -a
sudo docker images
```

These commands check the separate Eureka EC2 using the SSH shortcut previously configured. Exit back to Gateway using `exit`.

Once Eureka is ready, run from Gateway:

```bash
curl -i --max-time 10 http://10.0.131.36:8761/
curl -i --max-time 10 -H 'Accept: application/json' http://10.0.131.36:8761/eureka/apps
sudo docker logs --tail 50 api-gateway
```

Later, verify registered services and actual Gateway routes with Postman. Those tests require the appropriate cross-account private networking and running microservices.

## 15. Deployment evidence and remaining tests

| Test | Status at time of documentation |
| --- | --- |
| CI pipeline produced image in ECR | Completed (user reported) |
| Image pulled onto Gateway EC2 | Verified in container output |
| Docker container running | Verified |
| EC2 and container port mapping 8080 | Verified |
| Netty and Spring Boot startup | Verified |
| Internal HTTP GET / | Verified: 404 as expected |
| External Postman GET / | Not yet verified |
| Actuator GET /actuator/health | Not yet verified |
| Eureka deployment and registration | Pending |
| End-to-end microservice routing | Pending |

## 16. RTO and RPO considerations

- **RTO (Recovery Time Objective):** Docker restart policy helps restore the application after a process or host restart. Keeping approved commit-tagged ECR images and these deployment commands makes manual recovery and rollback easier.
- **RPO (Recovery Point Objective):** The Gateway is intended to be stateless. Retain the source code, runtime configuration and previous approved images. Business data recovery belongs to the corresponding persistent microservices and databases.
- **Limitations:** A single EC2 instance is a single point of failure. This design does not guarantee a particular RTO or RPO. Measure recovery times through tests, and consider multi-AZ redundancy for a production environment.
- Use HTTP and IP-restricted access for this mini-project test. Real insurance data should not be transmitted over unencrypted public HTTP.

## References

- [AWS — Attach an IAM role to an EC2 instance](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/attach-iam-role.html)
- [AWS — AmazonEC2ContainerRegistryPullOnly managed policy](https://docs.aws.amazon.com/aws-managed-policy/latest/reference/AmazonEC2ContainerRegistryPullOnly.html)
- [AWS — ECR private registry authentication](https://docs.aws.amazon.com/AmazonECR/latest/userguide/registry_auth.html)
- [AWS — Pull an ECR image](https://docs.aws.amazon.com/AmazonECR/latest/userguide/docker-pull-ecr-image.html)
- [AWS — Install or update AWS CLI](https://docs.aws.amazon.com/cli/latest/userguide/getting-started-install.html)
- [Docker — Port publishing and mapping](https://docs.docker.com/engine/network/port-publishing/)
- [Docker — Start containers automatically](https://docs.docker.com/engine/containers/start-containers-automatically/)
- [Spring Boot — Externalized configuration](https://docs.spring.io/spring-boot/reference/features/external-config.html)
- [Spring Cloud Netflix — Eureka configuration](https://docs.spring.io/spring-cloud-netflix/reference/spring-cloud-netflix.html)
- [Spring Boot — Actuator endpoints](https://docs.spring.io/spring-boot/reference/actuator/endpoints.html)
