GRADLE ?= ./gradlew
R2 ?= radare2

.PHONY: all build test integration clean

all: build

build:
	$(GRADLE) assemble compileExamplesKotlin

test:
	$(GRADLE) check

integration:
	R2="$(R2)" R2PIPE_REQUIRE_R2=1 $(GRADLE) test --rerun-tasks --tests "*IntegrationTest"

clean:
	$(GRADLE) clean
