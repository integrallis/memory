| arm | dataset | faithful | minus gold (95% CI) | ROUGE-L | longer than dialogue | failed or blank | outcome |
|---|---|---|---|---|---|---|---|
| gold reference | samsum | 87/100 (0.870) | | | | | |
| gold reference | dialogsum | 88/100 (0.880) | | | | | |
| shuffled reference | samsum | 0/100 (0.000) | | | | | |
| shuffled reference | dialogsum | 1/100 (0.010) | | | | | |
| smollm2_360m_instruct_q8_0 | samsum | 7/25 (0.280) | -0.560 (-0.800, -0.320) | 0.193 | 6 | 0 | stopped |
| smollm2_360m_instruct_q8_0 | dialogsum | 16/25 (0.640) | -0.240 (-0.440, -0.040) | 0.233 | 6 | 0 | stopped |
| qwen_qwen2_5_0_5b_instruct_gguf_q4_k_m | samsum | 9/25 (0.360) | -0.480 (-0.680, -0.240) | 0.262 | 5 | 0 | stopped |
| qwen_qwen2_5_0_5b_instruct_gguf_q4_k_m | dialogsum | 17/25 (0.680) | -0.200 (-0.400, +0.040) | 0.226 | 6 | 0 | stopped |
| unsloth_qwen3_5_0_8b_gguf_q4_k_m | samsum | 15/25 (0.600) | -0.240 (-0.440, -0.040) | 0.243 | 6 | 0 | stopped |
| unsloth_qwen3_5_0_8b_gguf_q4_k_m | dialogsum | 15/25 (0.600) | -0.280 (-0.480, -0.080) | 0.247 | 1 | 0 | stopped |
| huggingfacetb_smollm2_1_7b_instruct_gguf_q4_k_m | samsum | 18/25 (0.720) | -0.120 (-0.320, +0.080) | 0.222 | 8 | 0 | stopped |
| huggingfacetb_smollm2_1_7b_instruct_gguf_q4_k_m | dialogsum | 9/25 (0.360) | -0.520 (-0.720, -0.280) | 0.181 | 3 | 0 | stopped |
| qwen_qwen2_5_1_5b_instruct_gguf_q4_k_m | samsum | 16/25 (0.640) | -0.200 (-0.400, +0.000) | 0.275 | 4 | 0 | stopped |
| qwen_qwen2_5_1_5b_instruct_gguf_q4_k_m | dialogsum | 18/25 (0.720) | -0.160 (-0.360, +0.040) | 0.253 | 0 | 0 | stopped |
| mradermacher_mixture_summarizer_qwen3_5_2b_gguf_q4_k_m | samsum | 16/25 (0.640) | -0.200 (-0.480, +0.080) | 0.192 | 6 | 0 | stopped |
| mradermacher_mixture_summarizer_qwen3_5_2b_gguf_q4_k_m | dialogsum | 15/25 (0.600) | -0.280 (-0.520, -0.040) | 0.185 | 8 | 0 | stopped |
| unsloth_qwen3_5_2b_gguf_q4_k_m | samsum | 0/25 (0.000) | -0.840 (-0.960, -0.680) | 0.082 | 25 | 0 | stopped |
| unsloth_qwen3_5_2b_gguf_q4_k_m | dialogsum | 0/25 (0.000) | -0.880 (-1.000, -0.760) | 0.093 | 24 | 0 | stopped |
| qwen3_1_7b_q8_0 | samsum | 18/25 (0.720) | -0.120 (-0.360, +0.120) | 0.214 | 8 | 0 | stopped |
| qwen3_1_7b_q8_0 | dialogsum | 22/25 (0.880) | +0.000 (-0.200, +0.200) | 0.212 | 0 | 0 | stopped |
| smollm3_3b_q4_k_m | samsum | 86/100 (0.860) | -0.010 (-0.100, +0.080) | 0.270 | 12 | 0 | not qualified |
| smollm3_3b_q4_k_m | dialogsum | 74/100 (0.740) | -0.140 (-0.250, -0.040) | 0.233 | 4 | 0 | not qualified |
| ibm_granite_granite_4_1_3b_gguf_q4_k_m | samsum | 24/25 (0.960) | +0.120 (-0.040, +0.280) | 0.234 | 9 | 0 | stopped |
| ibm_granite_granite_4_1_3b_gguf_q4_k_m | dialogsum | 24/25 (0.960) | +0.080 (-0.080, +0.240) | 0.273 | 0 | 0 | stopped |
| unsloth_qwen3_5_4b_gguf_q4_k_m | samsum | 22/25 (0.880) | +0.040 (-0.160, +0.240) | 0.211 | 8 | 0 | stopped |
| unsloth_qwen3_5_4b_gguf_q4_k_m | dialogsum | 20/25 (0.800) | -0.080 (-0.280, +0.120) | 0.215 | 0 | 0 | stopped |

Metric valid (gold minus shuffled >= 0.4 on both): True.
Winner (smallest qualifying candidate): None.
