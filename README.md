# Treadmill Bridge

App Android que lê a esteira ou o sensor da bike ergométrica por Bluetooth e repassa os dados ao relógio Garmin.

| Modo | Lê do equipamento | O relógio vê |
|---|---|---|
| Esteira | FTMS, Treadmill Data | Foot pod (RSC) |
| Bike | Sensor de velocidade (CSC) | Sensor de velocidade (CSC) |

O app nunca envia comandos à esteira. Requer Android 8 ou posterior.

## Baixar o APK

1. Abra a aba **Actions** e entre na execução mais recente de **Compilar APK**.
2. Em **Artifacts**, baixe o arquivo `.zip` (é preciso estar logado no GitHub).
3. Extraia e instale o `.apk` no celular.

Uma tag como `v0.1.0` também publica o APK em **Releases**.

## Usar

1. Escolha esteira ou bike.
2. Busque e conecte o equipamento.
3. Compare a velocidade com o painel e calibre, se precisar.
4. No relógio, adicione o sensor em **Sensores e acessórios**.
   - Esteira: tipo Foot Pod, com Velocidade e Distância em **Sempre**.
   - Bike: tipo Velocidade, com roda de **2105 mm**. A roda real da ergométrica é ajustada no app.

A opção de dados simulados testa a ligação com o relógio sem o equipamento.

## Limitações

- A esteira não informa cadência; no modo esteira, ela é **estimada** pela velocidade.
- O sensor aparece no relógio com o nome Bluetooth do celular.

## Assinatura fixa (opcional)

Sem configuração, cada compilação usa uma assinatura diferente, e é preciso desinstalar a versão anterior para instalar a nova. Para atualizar por cima, crie uma chave:

    keytool -genkeypair -keystore app.jks -alias bridge -keyalg RSA -validity 10000
    base64 -w0 app.jks

E cadastre em **Settings → Secrets and variables → Actions**: `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD` e `KEY_ALIAS`. Use a mesma senha para a chave e o arquivo, e não envie o `.jks` ao repositório.
