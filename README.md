# RitmoLink

App Android que lê a velocidade da esteira por Bluetooth e a repassa ao relógio, para registrar ritmo e distância corretos em corridas indoor.

O app só pede e lê dados; nunca envia comandos à esteira. Requer Android 8 ou posterior.

## Compatibilidade

| Esteira | Situação |
|---|---|
| FTMS (padrão Bluetooth para equipamentos) | Implementado conforme o padrão |
| Com sensor de corrida RSC | Implementado conforme o padrão |
| WalkingPad / KingSmith | Experimental |
| FitShow (nome começa com `FS-`) | Experimental |

| Relógio vê o celular como | Para |
|---|---|
| Foot pod (RSC) | Garmin e outros relógios que aceitam foot pod Bluetooth |
| Esteira (FTMS) | Relógios e apps que se conectam a esteiras; experimental |

Esteira não reconhecida? Conecte-a no app e use **Enviar diagnóstico da esteira**. O texto traz os serviços Bluetooth e os últimos pacotes, o que permite acrescentar suporte.

## Baixar o APK

1. Abra a aba **Actions** e entre na execução mais recente de **Compilar APK**.
2. Em **Artifacts**, baixe o arquivo `.zip` (é preciso estar logado no GitHub).
3. Extraia e instale o `.apk` no celular.

Uma tag como `v0.1.0` também publica o APK em **Releases**.

## Usar

1. Busque e conecte a esteira.
2. Compare a velocidade com o painel e calibre, se precisar. A calibração é guardada por esteira.
3. No relógio, adicione o celular como Foot Pod. No Garmin, deixe Velocidade e Distância em **Sempre**.

A opção de dados simulados testa a ligação com o relógio sem a esteira.

## Limitações

- Quando a esteira não informa passos, a cadência é **estimada** pela velocidade.
- O sensor aparece no relógio com o nome Bluetooth do celular.
- Esteiras sem Bluetooth, ou com protocolo fechado (como iFit), não funcionam.

## Referências de protocolo

Os formatos WalkingPad e FitShow foram implementados a partir da documentação em código de [ph4-walkingpad](https://github.com/ph4r05/ph4-walkingpad) e [qdomyos-zwift](https://github.com/cagnulein/qdomyos-zwift).

## Assinatura fixa (opcional)

Sem configuração, cada compilação usa uma assinatura diferente, e é preciso desinstalar a versão anterior para instalar a nova. Para atualizar por cima, crie uma chave:

    keytool -genkeypair -keystore app.jks -alias bridge -keyalg RSA -validity 10000
    base64 -w0 app.jks

E cadastre em **Settings → Secrets and variables → Actions**: `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD` e `KEY_ALIAS`. Use a mesma senha para a chave e o arquivo, e não envie o `.jks` ao repositório.
