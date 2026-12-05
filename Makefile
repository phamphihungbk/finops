SHELL := /bin/bash
KIND_CLUSTER ?= finops
KIND_NAMESPACE ?= finops
IMAGE ?= auto
KIND_STATE ?= .finops-kind/$(KIND_CLUSTER)
export KIND_CLUSTER KIND_NAMESPACE IMAGE KIND_STATE

.PHONY: doctor setup dev infra-up infra-status infra-down build test check image-build cluster-up image-load deploy k8s-up status logs port-forward undeploy cluster-down metrics-up k8s-verify

doctor setup dev infra-up infra-status infra-down:
	@bash scripts/local-dev.sh $@

build:
	./gradlew bootJar

test:
	./gradlew test

check:
	./gradlew check

image-build: build
	@bash scripts/kind-dev.sh image-build

cluster-up image-load deploy status logs port-forward undeploy cluster-down metrics-up k8s-verify:
	@bash scripts/kind-dev.sh $@

k8s-up:
	$(MAKE) cluster-up
	$(MAKE) image-build
	$(MAKE) image-load
	$(MAKE) deploy
