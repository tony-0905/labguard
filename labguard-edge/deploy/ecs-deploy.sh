#!/usr/bin/env bash
# 构建并推送 LabGuard edge 镜像到华为云 SWR，然后在 ECS 上启动。
# 使用前先 export 下面这些变量，或写进 /etc/labguard/edge.env。
set -euo pipefail

SWR_REGISTRY="${SWR_REGISTRY:?需要 SWR_REGISTRY，例如 swr.cn-north-4.myhuaweicloud.com}"
SWR_ORG="${SWR_ORG:?需要 SWR_ORG，例如 labguard}"
IMAGE_TAG="${IMAGE_TAG:-0.1.0}"
IMAGE="${SWR_REGISTRY}/${SWR_ORG}/labguard-edge:${IMAGE_TAG}"

echo "==> build ${IMAGE}"
docker build -t "${IMAGE}" .

echo "==> login SWR"
docker login "${SWR_REGISTRY}" -u "${SWR_USERNAME:?需要 SWR_USERNAME}" -p "${SWR_PASSWORD:?需要 SWR_PASSWORD}"

echo "==> push ${IMAGE}"
docker push "${IMAGE}"

cat <<EOF

镜像已推送：${IMAGE}

在 ECS 上执行：
  docker pull ${IMAGE}
  docker run -d --name labguard-edge --restart unless-stopped \\
    --env-file /etc/labguard/edge.env \\
    -p 8080:8080 \\
    ${IMAGE}

验证：
  curl http://127.0.0.1:8080/api/health
EOF
