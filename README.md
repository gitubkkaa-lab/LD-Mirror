# LD Mirror

App Android para espelhar a tela do celular na TV pelos cabos USB→HDMI **LD39 / LD29**, com foco em **latência baixa** para jogos.

- Android 8.0+ (testado com Moto G84, Android 17)
- Kotlin, sem bibliotecas externas (APK de ~150 KB)
- Interface em português

## Recursos

- **Protocolo dos cabos LD39/LD29 ("onebit")**: o celular funciona como acessório USB (AOA) ou como host USB (o cabo aparece como `18D1:2D04` "Mirroring Suit")
- **Modos**: Jogo, Jogo leve, Equilibrado, Cinema e Economia, além do Personalizado com perfis salvos. Os 5 lugares da tela inicial podem ser trocados por perfis próprios, e os modos padrão continuam guardados
- **Baixa latência**:
  - codificador de vídeo por hardware recebendo a tela direto (cópia zero), sem B-frames, com prioridade de tempo real
  - fila de 1 quadro, intra-refresh, bitrate adaptativo, estabilizador de quadros
  - escada automática de resolução/fps quando o celular fica sobrecarregado
- **Exibição imediata no cabo**: o SPS do H.264 é reescrito (sem reordenação) para o decodificador não segurar quadros. Validado com FFmpeg em `app/src/test`
- **Tela cheia sem cortes**: a tela é esticada para 16:9 pela GPU do celular
- **Resolução na TV**: 720p/1080p a 50/60 Hz, ou 4K. O fps acompanha a frequência da saída
- **Medidor de latência flutuante** (Geral / Celular / Cabo / TV), com calibração pela câmera traseira
- **Reconexão automática**: a conexão com o cabo continua aberta entre um "Parar" e o próximo "Iniciar"
- **Notificações durante o espelhamento** (Android 15+): podem ser liberadas por root, por ADB ou seguindo um tutorial
- Tema claro/escuro e diagnóstico completo (log, cabo, codificadores)

## Compilar

Requisitos: JDK 17+ e Android SDK (plataforma 35).

```bash
echo "sdk.dir=/caminho/para/Android/Sdk" > local.properties
./gradlew assembleRelease
```

O APK sai em `app/build/outputs/apk/release/`.

### Assinatura

Sem configurar nada, o release é assinado com a chave de **depuração** (serve para testar). Para assinar com a sua chave:

1. Gere uma chave (comando no `keystore.properties.example`).
2. Copie `keystore.properties.example` para `keystore.properties` e preencha.

`keystore.properties` e `*.jks` estão no `.gitignore`: **nunca** publique a sua chave.

### Teste do ajuste de SPS (opcional)

O teste lê arquivos `.h264` de uma pasta (`SPS_TEST_DIR`), reescreve o SPS e grava as versões ajustadas:

```bash
SPS_TEST_DIR=/pasta/com/arquivos-h264 ./gradlew :app:testReleaseUnitTest
```

Sem `SPS_TEST_DIR`, o teste é pulado.

## Estrutura

```
app/src/main/java/com/ldmirror/app/
├── core/   captura, codificação, envio USB, protocolo do cabo (OneBit.kt), SPS, perfis
└── ui/     telas (inicial, configurações, aba de modos, diagnóstico, calibração, medidor)
```

| Arquivo | Função |
|---|---|
| `core/MirrorPipeline.kt` | núcleo: VirtualDisplay → codificador → fila → envio, controle de latência |
| `core/OneBit.kt` | protocolo dos cabos LD39/LD29 e transportes AOA/host |
| `core/VideoEncoder.kt` | configuração do MediaCodec (baixa latência, perfis, intra-refresh) |
| `core/SpsFixer.kt` | reescrita do SPS para exibição imediata |
| `core/GlScaler.kt` | tela cheia esticada pela GPU |
| `core/MirrorService.kt` | serviço em primeiro plano, reconexão, abertura do cabo |

## Protocolo do cabo (onebit, v2)

Os pacotes são little-endian, no formato `u32 tamanho | canal (ASCII invertido) | u32 magic | u32 valor | dados`.

1. O cabo manda batimentos de 4 bytes. No modo AOA o app devolve o mesmo pacote; no modo host responde com 4 bytes zerados.
2. `SYNC` → o app responde com a versão 2.
3. `LIVE` → o app responde `LIVE`.
4. `MIRR` + `STAR` → o app responde com a resolução e o bitrate do vídeo.
5. Vídeo: `MIRR` + `VDAT` + timestamp + ângulo + tamanho + H.264 Annex-B.
6. Canal `APP_`:
   - SyncInfo, LiveInfo e ScreenInfo (a cada 2 s)
   - tela cheia do cabo (44)
   - resolução de saída para a TV (14)
   - informações do cabo (36)

Modo host: envio em blocos de **16 KB**, com um pacote vazio quando o tamanho é múltiplo de 512.

## Aviso

Projeto independente, sem ligação com o fabricante dos cabos nem com o app oficial. Ele implementa o protocolo do cabo só para que ele funcione com este app (interoperabilidade). O repositório não contém código nem arquivos do app oficial.
