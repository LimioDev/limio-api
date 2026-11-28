package com.limio.api.modulos.financeiro.actions.service.asaas;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.limio.api.modulos.financeiro.excecao.CartaoInvalidoException;
import com.limio.api.modulos.financeiro.excecao.GatewayIndisponivelException;

/**
 * Cliente HTTP do Asaas (ETI-81) — {@code asaas.base-url} escolhe sandbox ou produção, nunca
 * hardcoded; ver {@code application.properties}. Autenticação por header {@code access_token} (padrão
 * do Asaas, não é Bearer).
 *
 * <p>Erro 401/403 (chave inválida/sem permissão) e 5xx/timeout são {@link GatewayIndisponivelException}
 * — problema de configuração ou do provedor, não do cartão. Qualquer outro 4xx na criação da cobrança é
 * tratado como recusa do cartão: é o caso dominante desse endpoint quando customer e token já são
 * válidos. Ajustar se o sandbox revelar um código de erro do Asaas que precise de tratamento próprio.
 *
 * <p>Na cobrança, a {@link GatewayIndisponivelException} diz se o Asaas pode ter cobrado: não quando a
 * conexão nem abriu ou a chave foi recusada (401/403); talvez quando a requisição chegou e a resposta se
 * perdeu (timeout de leitura), veio 5xx ou veio 2xx sem id
 * ({@link GatewayIndisponivelException#resultadoIncerto()}).
 *
 * <p>2xx com id só é cobrança aprovada com {@code status} {@code CONFIRMED}/{@code RECEIVED}. Outro status
 * ({@code PENDING}, {@code AWAITING_RISK_ANALYSIS}) também é resultado incerto: o GOLD não é ativado e a
 * pendência espera o aviso do Asaas pelo webhook.
 *
 * <p>O timeout de conexão ({@code asaas.connect-timeout}) é menor que o de leitura ({@code asaas.timeout}) de
 * propósito: o timer de leitura do Spring começa a contar já na conexão e lança um
 * {@code HttpTimeoutException} genérico. Com os dois iguais, um Asaas inacessível podia vencer pelo timer de
 * leitura e virar "resultado incerto" sem ter saído nenhum byte.
 */
@Component
@ConditionalOnProperty(name = "financeiro.gateway.provedor", havingValue = "asaas")
public class AsaasClient {

    private static final Logger log = LoggerFactory.getLogger(AsaasClient.class);
    private static final String BILLING_TYPE_CARTAO = "CREDIT_CARD";
    private static final Set<String> STATUS_APROVADOS = Set.of("CONFIRMED", "RECEIVED");

    private final RestClient restClient;

    public AsaasClient(@Value("${asaas.base-url}") String baseUrl, @Value("${asaas.api-key}") String apiKey,
            @Value("${asaas.timeout:10s}") Duration timeout,
            @Value("${asaas.connect-timeout:3s}") Duration connectTimeout) {
        if (connectTimeout.compareTo(timeout) >= 0) {
            throw new IllegalStateException("asaas.connect-timeout precisa ser menor que asaas.timeout");
        }
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(connectTimeout).build());
        requestFactory.setReadTimeout(timeout);
        this.restClient = RestClient.builder()
                .baseUrl(baseUrl)
                .defaultHeader("access_token", apiKey)
                .defaultHeader(HttpHeaders.USER_AGENT, "limio-api")
                .requestFactory(requestFactory)
                .build();
    }

    /** Cria o customer no Asaas. {@code externalReference} é o usuarioId, pra rastrear do lado do Asaas. */
    public String criarCliente(String nome, String cpf, String externalReference) {
        try {
            ClienteResposta resposta = restClient.post()
                    .uri("/customers")
                    .body(new ClienteRequest(nome, cpf, externalReference))
                    .retrieve()
                    .body(ClienteResposta.class);
            if (resposta == null || resposta.id() == null) {
                throw respostaInvalida("customers", false);
            }
            return resposta.id();
        } catch (RestClientResponseException e) {
            throw erroDeConfiguracaoOuIndisponivel(e, "customers");
        } catch (RestClientException e) {
            log.warn("Asaas indisponível ao criar customer: {}", e.getMessage());
            throw GatewayIndisponivelException.naoProcessada();
        }
    }

    /**
     * Cobra {@code valorCentavos} no cartão já tokenizado. {@code externalReference} leva a chave de
     * idempotência da {@code Cobranca}, pra o aviso do webhook achar a cobrança do LIMIO. Não é idempotência
     * do lado do Asaas: ele aceita uma segunda cobrança com o mesmo {@code externalReference}, por isso quem
     * evita cobrar duas vezes é a pendência {@code PENDENTE} do {@code AssinarGoldUseCase}.
     */
    public CobrancaResposta cobrar(String customerId, String creditCardToken, long valorCentavos,
            String externalReference) {
        double valor = valorCentavos / 100.0;
        String vencimento = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);
        try {
            CobrancaResposta resposta = restClient.post()
                    .uri("/payments")
                    .body(new CobrancaRequest(customerId, BILLING_TYPE_CARTAO, valor, vencimento, creditCardToken,
                            externalReference))
                    .retrieve()
                    .body(CobrancaResposta.class);
            if (resposta == null || resposta.id() == null) {
                throw respostaInvalida("payments", true);
            }
            if (!resposta.aprovada()) {
                log.warn("Asaas criou a cobrança {} com status {}: aguardando o aviso do webhook", resposta.id(),
                        resposta.status());
                throw GatewayIndisponivelException.resultadoIncerto();
            }
            return resposta;
        } catch (RestClientResponseException e) {
            if (configuracaoInvalida(e.getStatusCode())) {
                throw erroDeConfiguracaoOuIndisponivel(e, "payments");
            }
            if (e.getStatusCode().is5xxServerError()) {
                log.warn("Asaas respondeu {} ao cobrar: {}", e.getStatusCode(), e.getResponseBodyAsString());
                throw GatewayIndisponivelException.resultadoIncerto();
            }
            // 4xx que não é erro de chave/permissão: recusa do cartão (ex.: saldo insuficiente, cartão
            // expirado) — o chamador decide o que fazer com isso.
            log.info("Asaas recusou a cobrança (status {}): {}", e.getStatusCode(), e.getResponseBodyAsString());
            return CobrancaResposta.recusada();
        } catch (RestClientException e) {
            log.warn("Asaas indisponível ao cobrar: {}", e.getMessage());
            throw conexaoNaoAbriu(e) ? GatewayIndisponivelException.naoProcessada()
                    : GatewayIndisponivelException.resultadoIncerto();
        }
    }

    /**
     * A requisição nem saiu (host não resolvido, conexão recusada ou timeout de conexão): o Asaas não
     * recebeu a cobrança. Qualquer outra falha de I/O pode ter acontecido depois de a cobrança chegar.
     */
    static boolean conexaoNaoAbriu(Throwable erro) {
        for (Throwable causa = erro; causa != null; causa = causa.getCause()) {
            if (causa instanceof ConnectException || causa instanceof UnknownHostException
                    || causa instanceof HttpConnectTimeoutException) {
                return true;
            }
        }
        return false;
    }

    /**
     * Tokeniza o cartão — único lugar do LIMIO que toca número/CVV, e só pra repassar ao Asaas, nunca pra
     * persistir (TokenizarCartaoUseCase descarta tudo menos o token devolvido). {@code remoteIp} é o IP de
     * quem está cadastrando o cartão (exigência do Asaas, antifraude).
     */
    public TokenizarResposta tokenizarCartao(String customerId, String holderName, String numero,
            String expiryMonth, String expiryYear, String ccv, String holderNome, String holderEmail,
            String holderCpf, String holderCep, String holderNumeroEndereco, String holderTelefone,
            String remoteIp) {
        try {
            TokenizarResposta resposta = restClient.post()
                    .uri("/creditCard/tokenize")
                    .body(new TokenizarRequest(customerId,
                            new CartaoRequest(holderName, numero, expiryMonth, expiryYear, ccv),
                            new HolderInfoRequest(holderNome, holderEmail, holderCpf, holderCep,
                                    holderNumeroEndereco, holderTelefone),
                            remoteIp))
                    .retrieve()
                    .body(TokenizarResposta.class);
            if (resposta == null || resposta.creditCardToken() == null) {
                throw respostaInvalida("creditCard/tokenize", false);
            }
            return resposta;
        } catch (RestClientResponseException e) {
            if (configuracaoInvalida(e.getStatusCode())) {
                throw erroDeConfiguracaoOuIndisponivel(e, "creditCard/tokenize");
            }
            log.info("Asaas recusou tokenizar o cartão (status {}): {}", e.getStatusCode(), e.getResponseBodyAsString());
            throw new CartaoInvalidoException();
        } catch (RestClientException e) {
            log.warn("Asaas indisponível ao tokenizar cartão: {}", e.getMessage());
            throw GatewayIndisponivelException.naoProcessada();
        }
    }

    private static boolean configuracaoInvalida(HttpStatusCode status) {
        return status.value() == 401 || status.value() == 403;
    }

    private GatewayIndisponivelException erroDeConfiguracaoOuIndisponivel(RestClientResponseException e, String recurso) {
        log.error("Asaas respondeu {} em /{} (verifique asaas.api-key/asaas.base-url): {}", e.getStatusCode(),
                recurso, e.getResponseBodyAsString());
        return GatewayIndisponivelException.naoProcessada();
    }

    /** 2xx sem id. {@code incerto}: o recurso cria cobrança, então ela pode ter sido criada mesmo assim. */
    private GatewayIndisponivelException respostaInvalida(String recurso, boolean incerto) {
        log.error("Asaas devolveu 2xx sem id em /{}", recurso);
        return incerto ? GatewayIndisponivelException.resultadoIncerto() : GatewayIndisponivelException.naoProcessada();
    }

    record ClienteRequest(String name, String cpfCnpj, String externalReference) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ClienteResposta(String id) {
    }

    record CobrancaRequest(String customer, String billingType, double value, String dueDate,
            String creditCardToken, String externalReference) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CobrancaResposta(String id, String status, CartaoResposta creditCard) {

        static CobrancaResposta recusada() {
            return new CobrancaResposta(null, "RECUSADA", null);
        }

        /** Cobrança criada e confirmada. Criada com outro status (análise de risco, por exemplo) não conta. */
        public boolean aprovada() {
            return id != null && status != null && STATUS_APROVADOS.contains(status);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CartaoResposta(String creditCardBrand, String creditCardNumber) {

        /** Asaas devolve mascarado, ex.: {@code "****1234"}. */
        public String ultimos4() {
            return creditCardNumber == null ? null : creditCardNumber.substring(Math.max(0, creditCardNumber.length() - 4));
        }
    }

    record CartaoRequest(String holderName, String number, String expiryMonth, String expiryYear, String ccv) {
    }

    record HolderInfoRequest(String name, String email, String cpfCnpj, String postalCode, String addressNumber,
            String phone) {
    }

    record TokenizarRequest(String customer, CartaoRequest creditCard, HolderInfoRequest creditCardHolderInfo,
            String remoteIp) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TokenizarResposta(String creditCardToken, String creditCardBrand, String creditCardNumber) {

        /** Asaas devolve mascarado, ex.: {@code "****1234"}. */
        public String ultimos4() {
            return creditCardNumber == null ? null : creditCardNumber.substring(Math.max(0, creditCardNumber.length() - 4));
        }
    }
}
