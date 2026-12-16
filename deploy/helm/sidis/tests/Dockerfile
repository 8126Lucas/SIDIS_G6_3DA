FROM ubuntu:24.04
ARG DEBIAN_FRONTEND=noninteractive

RUN apt-get update && apt-get install -y --no-install-recommends \
      bash curl ca-certificates tar openssl python3 procps jq openjdk-21-jdk-headless nodejs npm \
    && rm -rf /var/lib/apt/lists/*

RUN ARCH="$(dpkg --print-architecture)" \
    && curl -fsSLo /usr/local/bin/kubectl \
       "https://dl.k8s.io/release/$(curl -fsSL https://dl.k8s.io/release/stable.txt)/bin/linux/${ARCH}/kubectl" \
    && chmod +x /usr/local/bin/kubectl \
    && curl -fsSL https://raw.githubusercontent.com/helm/helm/main/scripts/get-helm-3 | bash

COPY container-entrypoint.sh /usr/local/bin/sidis-entrypoint
RUN sed -i 's/\r$//' /usr/local/bin/sidis-entrypoint && chmod +x /usr/local/bin/sidis-entrypoint

ENTRYPOINT ["/usr/local/bin/sidis-entrypoint"]
CMD ["./run-all.sh"]