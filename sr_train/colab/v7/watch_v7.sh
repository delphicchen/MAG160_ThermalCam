#!/usr/bin/env bash
# 監控 v7 熱像超分的 Colab 訓練（sr_train/PLAN_V7.md）：每 30 秒更新，Ctrl-C 離開。
# 每輪一段：三個模型各一行（RUN／STOP、iter、每步秒數、剩餘時間、loss、已存的 checkpoint），最後一行是 GPU。
F=${OUT:-$HOME/.cache/mv_work/v7}/status.log
watch -n 30 "tail -n 24 '$F'"
