#!/bin/sh
# Optional: rebuild the jar (needs JDK 11+)
mkdir -p out && javac -d out QuickChatDesktop.java && cp gsf.ttf gsf-medium.ttf gsf-bold.ttf out/ && jar cfe QuickChatDesktop.jar QuickChatDesktop -C out .
