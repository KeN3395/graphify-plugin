PHPSTORM_PATH ?= /Applications/PhpStorm.app
JAVA_HOME ?= $(PHPSTORM_PATH)/Contents/jbr/Contents/Home
GRADLE ?= ./gradlew
PYTHON ?= python3

export JAVA_HOME

.PHONY: zip test run
zip:
	"$(GRADLE)" "-PphpStormPath=$(PHPSTORM_PATH)" buildPlugin verifyPluginStructure

test:
	"$(PYTHON)" -m unittest discover -s engine

run:
	"$(GRADLE)" "-PphpStormPath=$(PHPSTORM_PATH)" runIde
