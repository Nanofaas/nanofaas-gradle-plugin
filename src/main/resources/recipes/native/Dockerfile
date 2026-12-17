# The target architecture determines both GraalVM and the native executable.
FROM oraclelinux:9-slim AS builder
ARG TARGETARCH
ARG GRAALVM_DISTRIBUTION
RUN microdnf install -y ca-certificates curl findutils gcc gcc-c++ git glibc-devel gzip tar zlib-devel && microdnf clean all
COPY install-graalvm.sh /install-graalvm.sh
RUN sh /install-graalvm.sh "$TARGETARCH" 25.6.5.1 25.0.5.1 "$GRAALVM_DISTRIBUTION"
ENV JAVA_HOME=/opt/graalvm
ENV PATH="$JAVA_HOME/bin:$PATH"

# Recreate a clean shallow checkout for the component's settings and composite verification.
ARG SDK_ORIGIN
ARG SDK_REVISION
RUN git init -q /sdk && git -C /sdk remote add origin "$SDK_ORIGIN"
COPY objects/ /sdk/.git/objects/
COPY shallow /sdk/.git/shallow
RUN git -C /sdk checkout --detach "$SDK_REVISION" && test "$(git -C /sdk rev-parse HEAD)" = "$SDK_REVISION"
ARG SDK_ROOT
ARG SDK_PROJECT
ARG SDK_ID
ARG SDK_VERSION
ENV NANOFAAS_SDK=$SDK_ROOT NANOFAAS_VERIFY_DIR=$SDK_ROOT/$SDK_PROJECT NANOFAAS_VERIFY_ID=/tmp/sdk-id \
    NANOFAAS_VERIFY_SDK=$SDK_ID NANOFAAS_VERIFY_VERSION=$SDK_VERSION
COPY verify.gradle stage-native.gradle /
WORKDIR /component
COPY component/ ./
RUN chmod +x gradlew
RUN --mount=type=cache,target=/root/.gradle,sharing=locked @GRADLE_COMMAND@

FROM scratch AS native-executable
COPY --from=builder /export/ /

FROM gcr.io/distroless/cc-debian13:nonroot AS recipe-native
ENV NANOFAAS_RUNTIME_BASE_IMAGE=gcr.io/distroless/cc-debian13:nonroot
WORKDIR /app
COPY --from=builder /export/ /app/
EXPOSE 8080
ENTRYPOINT ["/app/application"]
