# AuroLink — Android Auto via USB para multimídias com CarbitLink

<p align="center">
  <a href="README.md">🇷🇺 Русский</a> ·
  <a href="README.en.md">🇬🇧 English</a> ·
  <a href="README.es.md">🇪🇸 Español</a> ·
  <b>🇧🇷 Português</b> ·
  <a href="README.ar.md">🇸🇦 العربية</a>
</p>

<p align="center">
  <img src="docs/readme/aurolink-banner.svg" alt="AuroLink" width="100%" />
</p>

**AuroLink** é um aplicativo Android gratuito e de código aberto que substitui adaptadores USB externos CarbitLink / EasyConnection. Basta conectar o celular com um cabo USB de dados comum à central multimídia original do carro para ter **Android Auto real em tela cheia** (Google Maps, Waze, Spotify, YouTube Music, chamadas e assistente de voz).

Compatível com veículos equipados com multimídia CarbitLink / EasyConnection (**Jetour, Chery, Omoda, Jaecoo, Geely, Changan, Exeed, Kaiyi** e outros).

---

## Baixar

👉 **[Baixar a versão mais recente do AuroLink (APK) em Releases](https://github.com/ErmolinSA/AuroLink/releases)**

> Escolha o arquivo **`AuroLink-0.0.4-beta-release.apk`** (compilação oficial assinada, pacote `dev.aurolink.app`).  
> Requer **Android 10 ou superior** e **Android Auto** instalado (geralmente já vem nativo no Android).

---

## Configuração em 3 minutos (passo a passo)

### Passo 1. Instalar o APK
1. Baixe o arquivo `AuroLink-0.0.4-beta-release.apk` no celular e abra-o.
2. Se o Android pedir permissão para instalar pelo navegador ou Telegram, ative **"Permitir desta fonte"**.
3. **Por que aparece um aviso do Google Play Protect?**  
   Como o aplicativo é distribuído diretamente no GitHub (fora da Google Play), o Android exibe o aviso padrão para qualquer APK externo. Todo o código-fonte do AuroLink é aberto neste repositório.  
   Toque em **"Mais detalhes" → "Instalar mesmo assim"**.

---

### Passo 2. Permissões no AuroLink
Abra o **AuroLink** — na primeira execução aparecerá uma lista rápida de permissões. Complete de cima para baixo:

1. **Serviço de acessibilidade** — permite ao AuroLink iniciar o servidor do Android Auto automaticamente ao conectar o cabo USB.
   - Toque em **"Abrir AuroLink em Acessibilidade"** → selecione **AuroLink** → ative a chave.
   - **Se no Android 13+ (Samsung One UI, etc.) a chave ficar cinza ("Configuração restrita"):**
     1. Toque uma vez na chave cinza do AuroLink e clique em **OK** no aviso.
     2. Volte ao AuroLink e toque em **"Chave desativada? Abrir info do app"**.
     3. Toque em **⋮ (três pontos)** no canto superior direito → **"Permitir configurações restritas"** e confirme com PIN ou biometria.
     4. Abra novamente **Acessibilidade → Aplicativos instalados → AuroLink** e ative a chave.
2. **Otimização de bateria** — toque em **"Solicitar isenção"** para o Android não derrubar a conexão USB com a tela apagada.
3. **Microfone**, **Bluetooth do carro** e **Notificações** — toque em **"Permitir"**.

---

### Passo 3. Ativar uma única vez o modo desenvolvedor no Android Auto
Sem este passo, o Android Auto não aceita conexões do servidor de unidade principal:

1. Abra as **Configurações do celular** e pesquise por **"Android Auto"**.
2. Role até o final e encontre **"Versão"** (ou *"Informações de versão e permissão"*).
3. Toque em **"Versão" 10 vezes seguidas** → confirme com **OK** em *"Permitir configurações de desenvolvedor?"*.

*(Feito apenas uma vez — depois disso, o AuroLink inicia o servidor do Android Auto automaticamente em segundo plano.)*

---

### Passo 4. Conectar ao veículo
1. **Emparelhe o Bluetooth do carro** com o celular (uma vez; depois conecta automaticamente).
2. **Conecte o celular à porta USB do carro** usando um cabo de dados de boa qualidade.
3. Se o Android perguntar qual app abrir para o acessório USB, escolha **AuroLink** e toque em **"Sempre"**.
4. Em poucos segundos o **Android Auto em tela cheia** abrirá na tela do carro — você já pode desligar a tela do celular.

---

## Perguntas frequentes (FAQ)

### Preciso conectar o Bluetooth? O som não vai pelo cabo USB?
Sim, o Bluetooth é necessário. A maioria das centrais CarbitLink não abre canais de áudio via USB e transmite mídia e microfone pelo Bluetooth original do carro. Isso deixa toda a banda USB livre para vídeo fluido em `1920×1080 @ 60 fps`. Se o Bluetooth estiver desconectado, o áudio sai pelo alto-falante do celular.

### A música engasga quando uso navegação e player ao mesmo tempo
1. Nas **Configurações do celular → Aplicativos**, defina **Bateria → Sem restrições** para o app de navegação (Waze / Maps) e para o app de música.
2. Em **Configurações do AuroLink → Android Auto → Microfone / alto-falante**, você pode alternar para **"O celular reproduz música e avisos diretamente via Bluetooth do carro"**.

### A tela do carro fica travada em "AA: iniciando servidor…"
Quase sempre falta concluir o **Passo 3** (modo desenvolvedor no Android Auto). Toque 10 vezes em "Versão" nas configurações do Android Auto e clique em "OK". Para confirmar, toque em `⋮` no canto superior direito e verifique se aparece **"Iniciar servidor da unidade principal"**.

### Como sair do Android Auto em tela cheia?
- Toque no ícone padrão **Sair** na lista de aplicativos do Android Auto, **ou**
- **Pressione e segure por 2 segundos** o canto superior esquerdo da tela do carro.

### Como enviar um log se algo der errado?
1. Na tela inicial do AuroLink toque no botão circular de **Logs** (ao lado das Configurações) ou vá em **Configurações → Depuração → Logs e diagnóstico**.
2. Ative **"Modo de depuração e logs"** (não reduz a qualidade do vídeo nem os 60 fps).
3. Depois do ocorrido, salve o relatório em **Downloads** ou envie pelo **Telegram** e anexe o arquivo em uma Issue neste repositório.

---

## Principais recursos

- **Tudo automático:** resolução, taxa de quadros (até 60 fps), bitrate e escala DPI são configurados automaticamente para a tela do seu carro.
- **Fluxo direto H.264 (60 fps sem recodificação)** em telas 16:9 (`1920×1080` / `1280×720`) com alternância automática e segura para o codificador quando a central exibe ar-condicionado ou câmera de ré.
- **Reconexão USB automática:** reconecta sozinho após quedas de USB ou desligar e religar a ignição sem precisar desconectar o cabo.
- **Áudio estável:** mixer unificado de software para música, avisos de navegação, sons do sistema e microfone.
- **Multitoque direto** (zoom com dois dedos nos mapas) e botões Voltar / Início.
- **Permissões mínimas e privacidade:** **sem** leitura de notificações/SMS, **sem** permissão `CAMERA` (o leitor de QR usa Google Code Scanner), **sem** rastreamento GPS (no Android 13+ usa `NEARBY_WIFI_DEVICES` com `neverForLocation`; no Android 10–12 o sistema exige `ACCESS_FINE_LOCATION` apenas para descoberta Wi-Fi Direct), **sem** captura de tela (`MediaProjection`) e **sem** instalação silenciosa de APK; o serviço de acessibilidade é restrito exclusivamente ao pacote `com.google.android.projection.gearhead`.

---

## Compilar a partir do código-fonte

Requer **JDK 17** e **Android SDK 34**:

```bash
./gradlew clean testDebugUnitTest lintDebug assembleDebug
```

---

## Créditos e licença

Fork e evolução profunda de [JObersi10/CarAALink](https://github.com/JObersi10/CarAALink) (com melhorias adicionais estudadas a partir de `alimorgaan/AA-Bridge`).

Distribuído sob licença **GPL-3.0** — veja [LICENSE](LICENSE).
