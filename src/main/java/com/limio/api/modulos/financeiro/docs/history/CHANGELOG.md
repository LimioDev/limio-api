# Histórico — financeiro

Registre aqui, em ordem cronológica, decisões e mudanças de regra que não ficam óbvias só lendo o código.

Formato: uma seção `## AAAA-MM — título` por entrada neste arquivo, com o contexto do "porquê" da mudança.

## 2026-10 — esqueleto do módulo (TICKET-0044)

Primeiro desenho do módulo `financeiro`: só a porta `ConsultaPlanoPrestador` implementada
(`ConsultaPlanoPrestadorService`), sempre devolvendo FREE — `plano`, `assinatura_gold`, `cobranca`,
`meio_pagamento` e `documento_fiscal` ainda não existiam.

## 2026-11 — assinar o plano GOLD (ETI-81)

Implementação completa do módulo: entidades `plano`, `meio_pagamento`, `assinatura_gold`, `cobranca`
(subentidade de `assinatura_gold`) e `documento_fiscal` (subentidade de `cobranca`); `GoldController`
(`GET /financeiro/gold`, `POST /financeiro/gold/assinatura`); gateway de pagamento simulado
(`GatewayPagamentoSimulado` — nenhum provedor real escolhido ainda pelo tech lead).

Decisões:

- **`usuarioId` em vez de `perfilPrestadorId`.** `assinatura_gold` e `meio_pagamento` guardam o id do
  usuário, igual `ConsultaPlanoPrestador.planoAtual(UUID prestadorId)` já fazia — evita `financeiro`
  importar `modulos.perfil` só pra saber o id do perfil (ADR-0001).
- **GOLD é derivado de `assinatura_gold.status = ATIVA`, não um campo em `PerfilPrestador`.** A redação
  original do card ("marca `PerfilPrestador.isGoldAtivo`") preexiste à porta `ConsultaPlanoPrestador`
  (ETI-79): `financeiro` não pode escrever num campo do módulo `perfil` sem evento/import cruzado, e a
  porta já existia pronta pra ler o status direto daqui. `ConsultaPlanoPrestadorService` passou a
  consultar `AssinaturaGoldService` em vez de devolver FREE fixo — nenhuma mudança em `perfil`.
- **Cobrança recusada não persiste nada.** O AC só pede gravar `Cobranca` na aprovação; na recusa o
  Prestador permanece FREE e nada é escrito (nem a tentativa). Evita decidir, sem o PO, o que uma trilha
  de auditoria de recusas precisaria guardar.
- **`chaveIdempotencia` gerada no servidor.** O contrato da API não tem campo de idempotência do
  cliente (entrada é só `codigoPlano` + `gatewayToken`). A proteção real contra clique duplo é a trava
  transacional (`EscopoTrava.ASSINATURA_GOLD`, por usuário) + a unicidade de `assinatura_gold.usuario_id`;
  `chave_idempotencia` (índice único em `cobranca`) é a rede de segurança se a trava falhar sob corrida
  real, mesmo padrão de `uk_aplicacao_par_ativo` em `anuncio`.
- **`bandeira`/`ultimos4` vêm da resposta do gateway, não do request.** Mantém o contrato de entrada
  igual ao da tabela do card (`codigoPlano`, `gatewayToken`); o gateway real devolve esses dados na
  tokenização/cobrança, então `GatewayPagamentoSimulado` já simula isso na resposta.
- **`EmailService` próprio em `financeiro`**, não o de `auth`: módulo não importa classe de outro módulo
  (ADR-0001). Bean renomeado (`@Component("financeiroEmailService")`) porque o nome padrão colidia com o
  de `auth` no contexto Spring.
- **`StatusAssinatura.CANCELADA`** existe no enum mas nenhum fluxo o produz ainda — nasce com o card
  futuro "Cancelar assinatura GOLD" (US26/US27). `AssinarGoldUseCase` já sabe reativar a mesma linha
  nesse estado em vez de criar outra, pra não precisar de migração de dado quando o cancelamento chegar.

## 2026-11 — ETI-81: correções de review (PR #36)

Achados de code review no próprio PR, corrigidos antes do merge:

- **[Bloqueante] cobrança fora da transação.** A versão anterior cobrava dentro da `@Transactional` do
  `AssinarGoldUseCase`, segurando o advisory lock e uma conexão do pool durante a chamada HTTP (timeout
  de 10s) — uma falha depois da cobrança aprovada (gravar `AssinaturaGold`/`Cobranca`/`DocumentoFiscal`)
  desfazia a transação e deixava o cartão cobrado sem registro. Agora o fluxo é em três passos, no mesmo
  espírito do `PublicarAnuncioUseCase`: (1) `reservar` — transação curta que trava
  `EscopoTrava.ASSINATURA_GOLD`, valida e grava `AssinaturaGold` + `Cobranca` ambas `PENDENTE`; (2)
  cobra no gateway, fora de transação; (3) `confirmar` — segunda transação curta que ativa/grava o recibo
  (aprovado) ou cancela a pendência (recusado). `StatusAssinatura` ganhou `PENDENTE` e `StatusCobranca`
  ganhou `PENDENTE`, sem migração nova (coluna já era `VARCHAR`, nenhum valor passou do tamanho
  reservado). Consequência: **cobrança recusada agora persiste** `AssinaturaGold` `CANCELADA` e
  `Cobranca` `RECUSADA` (ao contrário da decisão original acima) — é o que sustenta a trava contra
  clique duplo depois que o lock solta no fim do passo 1.
- **Clique duplo / retry concorrente.** Como o índice único em `usuario_id` é só uma linha por usuário, a
  segunda tentativa que chega depois do passo 1 da primeira (lock já solto) encontra a linha `PENDENTE` e
  é recusada por `CobrancaEmAndamentoException` (409 `COBRANCA_EM_ANDAMENTO`), sem chamar o gateway de
  novo — não precisou mudar a chave de idempotência em si (ela já nasce só depois dessa checagem passar,
  então nunca se repete de fato entre duas tentativas que cheguem a chamar o gateway).
- **Pendência conhecida:** uma falha entre o passo 2 (cobrança) e o passo 3 (confirmação) deixa a linha
  `PENDENTE` — sem reconciliação automática ainda (o webhook do Asaas só loga). Novas tentativas do
  mesmo usuário recebem `COBRANCA_EM_ANDAMENTO` até alguém resolver manualmente.
- **[Bloqueante] `ClienteAsaas`/`ClienteAsaasRepository`/`ClienteAsaasService` saíram de
  `actions/service/asaas/` pra `financeiro/clienteasaas/`** — `actions/service/` é só integração externa
  (ADR-0001); entidade e repository ficam na raiz do módulo ou em subentidade. `ClienteAsaasResolver`
  (integração de fato: fala com o Asaas) continua em `actions/service/asaas/`. Efeito colateral bom: como
  a cobrança não roda mais dentro de transação, o cache do customer (criado antes da cobrança, dentro da
  chamada ao gateway) deixou de ser desfeito numa recusa — não nasce mais customer órfão no Asaas a cada
  tentativa recusada.
- **[Bloqueante] `TokenizarCartaoUseCase` não depende mais do `AsaasClient`.** Ganhou `tokenizar(...)` na
  porta `GatewayPagamento` (`GatewayPagamentoSimulado` devolve um token fake, `GatewayPagamentoAsaas`
  delega pro `AsaasClient`); o usecase passou a depender só da porta e perdeu o `@ConditionalOnProperty`
  (existe sempre, como qualquer outro usecase). `CartaoController` manteve o dele — é decisão de produto
  (rota de teste pro sandbox Asaas, card ainda sem ticket), não limitação técnica.
- **`executar` do `TokenizarCartaoUseCase`** tinha 14 parâmetros, a maioria `String`, com `holderName`
  (nome impresso no cartão) e `holderNome` (nome do titular) lado a lado. Agora recebe `DadosCartao` e
  `TitularCartao` (`actions/service/`, sem Spring, sem ser o record HTTP).
- **`Plano.fimDoCiclo(inicio)`** substitui o `switch` sobre `CicloPlano` que estava no usecase — regra do
  próprio plano, não de quem assina.
- **`exigirPrestador`** estava repetido em `AssinarGoldUseCase`, `ConsultarGoldUseCase` e
  `TokenizarCartaoUseCase` — extraído pra `ExigirPrestadorHelper` (`actions/helper/`).
- **`AsaasWebhookController`**: a comparação do token do header virou `MessageDigest.isEqual` via
  `WebhookTokenHelper` (tempo constante, recomendado pra segredo) em vez de `String.equals`; o payload
  (`AsaasWebhookPayload` → `AsaasWebhookRequest`) saiu do controller pra `records/`, padrão do projeto.
- **`EmailService` renomeado pra `ReciboGoldEmailService`** — nome específico em vez do qualificador
  `@Component("financeiroEmailService")` pra evitar colisão com o bean de `auth`.

## 2026-11 — ETI-81: cartão salvo e assinatura presa em `PENDENTE` (review da limio-app#36)

O front do ETI-82 (limio-app#36) achou dois problemas ao integrar; o terceiro apareceu ao corrigir.

- **`gatewayToken` virou opcional.** O app não tem o token do cartão: `GET /financeiro/gold` devolve só
  bandeira e últimos 4, e o card proíbe digitar o cartão no LIMIO. Sem o token, a cobrança usa o
  `meio_pagamento` salvo, que não é regravado (o Asaas nem sempre devolve `creditCard` na cobrança, e
  regravar apagaria bandeira e últimos 4). Sem token e sem cartão salvo: `CARTAO_NAO_CADASTRADO` (422),
  verificado antes de reservar. O `gatewayToken` explícito continua valendo pro fluxo do
  `CartaoController` (sandbox Asaas).
- **Recusa presa em `PENDENTE`.** `PagamentoRecusadoException` era lançada dentro do `transacao.execute`
  do `confirmar`; o `TransactionTemplate` desfazia a transação e, com ela, o `cancelarPendencia()` e o
  `confirmarRecusada()`. Toda tentativa seguinte recebia `COBRANCA_EM_ANDAMENTO`. Agora `confirmar`
  devolve `Optional` vazio e a exceção sai depois do commit. Os testes não pegavam: o spec usa
  `TransactionOperations.withoutTransaction()` e o story só conferia `estaAtiva() == false`, que vale
  também pra `PENDENTE`. O story passou a conferir o status gravado e a nova tentativa.
- **Gateway indisponível preso em `PENDENTE`.** A `GatewayIndisponivelException` saía entre a reserva e a
  confirmação sem nada cancelar. Agora ela diz se a cobrança pode ter ocorrido
  (`cobrancaPodeTerOcorrido`): se não (conexão recusada, timeout de conexão, 401/403), a pendência é
  desfeita numa transação curta (`AssinaturaGold` `CANCELADA`, `Cobranca` no novo status `FALHOU`); se
  sim (timeout de leitura, 5xx, 2xx sem id), a linha continua `PENDENTE`, porque cancelar e deixar
  tentar de novo com outra `chaveIdempotencia` poderia cobrar duas vezes. A reconciliação dessa
  pendência fica com o webhook (ETI-85).
- **5xx do Asaas era tratado como recusa do cartão.** O `catch` de `RestClientResponseException` só
  separava 401/403; 500/502/503 caíam em `PAGAMENTO_RECUSADO`, contrariando o javadoc do `AsaasClient`.
  Agora 5xx é `GATEWAY_INDISPONIVEL` com resultado incerto.
- Sem migration: `cobranca.status` é `VARCHAR(10)` sem `CHECK`, e `FALHOU` cabe.

## 2026-11 — correções de review da PR #50 (ETI-139)

- **Cartão novo aprovado sem `creditCard` na resposta não derruba mais a confirmação.** `meio_pagamento.bandeira`
  e `ultimos4` são `NOT NULL`; gravar os dois nulos estourava a transação do `confirmar` depois de o Asaas ter
  cobrado, e a assinatura ficava `PENDENTE`. Agora o cartão novo só é gravado com bandeira e últimos 4; sem eles,
  fica o que já estava salvo (o `TokenizarCartaoUseCase` já gravou o mesmo token no fluxo do app).
- **Só `CONFIRMED`/`RECEIVED` ativam o GOLD.** Cobrança criada com outro status (`PENDING`,
  `AWAITING_RISK_ANALYSIS`) é resultado incerto: a pendência espera o aviso do webhook (ETI-85), em vez de ativar
  o plano e emitir recibo sem a cobrança estar confirmada.
- **`asaas.connect-timeout` (3s) separado de `asaas.timeout` (10s).** O timer de leitura do Spring começa a contar
  já na conexão; com os dois iguais, um Asaas inacessível podia virar "resultado incerto" sem nenhum byte enviado.
  O `AsaasClient` recusa subir se o de conexão não for menor.
- **Falha antes do `/payments` é "não processada".** Erro ao resolver o customer (ex.: dois requests criando o
  customer ao mesmo tempo) desfaz a pendência em vez de deixá-la presa. O `ClienteAsaasResolver` trata a corrida
  usando o customer que a outra requisição gravou. Se o próprio desfazer falhar, a falha vai como suprimida e no
  log, e a exceção do gateway continua sendo a que sobe.
- `GatewayIndisponivelException` ganhou `naoProcessada()` ao lado de `resultadoIncerto()`, com construtor privado:
  o significado aparece onde a exceção é criada.
- `externalReference` não é idempotência no Asaas (ele aceita duas cobranças com o mesmo valor); serve pro webhook
  achar a `Cobranca`. Quem evita cobrar duas vezes é a pendência `PENDENTE`.

## 2026-11 — ETI-85: renovação mensal do GOLD

Rotina `RenovarGoldUseCase` cobra o próximo ciclo no cartão salvo quando `data_fim_ciclo` passa, e o webhook do Asaas
deixou de só logar: `ProcessarAvisoPagamentoUseCase` resolve a cobrança sem resultado. Migration V45. Detalhe em
`docs/features/ETI-85-renovar-gold.md`.

Decisões:

- **Renovação pelo LIMIO, não assinatura recorrente do Asaas.** A ETI-81 cobra com cobrança avulsa e token salvo;
  passar a usar a assinatura do Asaas mudaria o fluxo de assinar. A "fila" das novas tentativas é
  `assinatura_gold.proxima_tentativa_em`, lida pela rotina (mesmo padrão das outras rotinas do projeto, sem
  infraestrutura de fila).
- **O Prestador segue GOLD durante as novas tentativas.** A assinatura continua `ATIVA` até a última recusa, quando
  vira `ENCERRADA` (status novo, com `encerrada_em`). `CANCELADA` continua só para a cobrança da assinatura recusada.
- **Gateway sem resposta não conta como tentativa** (status novo `FALHOU` em `cobranca`, o mesmo nome que a PR #50
  usa). O aviso do gateway ainda pode resolver essa cobrança, porque ele pode ter cobrado sem responder.
- **Tentativas em propriedade**, não em `Parametro` (sugestão do card): a tabela não existe.
- **Idempotência pela cobrança**: o aviso acha a cobrança pela `chave_idempotencia` (o `externalReference` mandado ao
  Asaas) e só muda cobrança ainda sem resultado. Não há tabela de eventos recebidos.
- **Avisos ao Prestador** saem como `CobrancaGoldAprovadaEvent` e `CobrancaGoldRecusadaEvent` em `comum/eventos`. O
  ouvinte é da US56. O recibo por e-mail da renovação reaproveita `ReciboEventosService`.
- **`renovacao_cancelada_em` nasce aqui, sem quem grave**: o card "Gerenciar a assinatura GOLD" grava; este só lê no
  fim do ciclo.
- **`AssinarGoldUseCase` não mudou**, para não conflitar com a PR #50; só `AssinaturaGold.reiniciarPendencia` limpa
  os campos novos ao assinar de novo.
