package com.limio.api.modulos.financeiro.actions.usecase;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import com.limio.api.comum.persistencia.TravaTransacional;
import com.limio.api.comum.persistencia.enums.EscopoTrava;
import com.limio.api.comum.seguranca.enums.PapelUsuario;
import com.limio.api.modulos.financeiro.actions.helper.ExigirPrestadorHelper;
import com.limio.api.modulos.financeiro.actions.service.GatewayPagamento;
import com.limio.api.modulos.financeiro.actions.service.ResultadoCobranca;
import com.limio.api.modulos.financeiro.assinaturagold.AssinaturaGold;
import com.limio.api.modulos.financeiro.assinaturagold.AssinaturaGoldService;
import com.limio.api.modulos.financeiro.assinaturagold.cobranca.Cobranca;
import com.limio.api.modulos.financeiro.assinaturagold.cobranca.CobrancaService;
import com.limio.api.modulos.financeiro.assinaturagold.cobranca.documentofiscal.DocumentoFiscal;
import com.limio.api.modulos.financeiro.assinaturagold.cobranca.documentofiscal.DocumentoFiscalService;
import com.limio.api.modulos.financeiro.eventos.GoldAssinadoEvent;
import com.limio.api.modulos.financeiro.excecao.AssinaturaJaAtivaException;
import com.limio.api.modulos.financeiro.excecao.CartaoNaoCadastradoException;
import com.limio.api.modulos.financeiro.excecao.CobrancaEmAndamentoException;
import com.limio.api.modulos.financeiro.excecao.GatewayIndisponivelException;
import com.limio.api.modulos.financeiro.excecao.PagamentoRecusadoException;
import com.limio.api.modulos.financeiro.excecao.PlanoNaoEncontradoException;
import com.limio.api.modulos.financeiro.meiopagamento.MeioPagamento;
import com.limio.api.modulos.financeiro.meiopagamento.MeioPagamentoService;
import com.limio.api.modulos.financeiro.plano.Plano;
import com.limio.api.modulos.financeiro.plano.PlanoService;

/**
 * UC — Prestador assina o plano GOLD (ETI-81): cobra no gateway e, se aprovado, grava
 * {@code AssinaturaGold} + {@code Cobranca} + {@code DocumentoFiscal} e publica
 * {@link GoldAssinadoEvent} pro recibo. Recusado: a assinatura fica {@code CANCELADA} (nunca chega a
 * {@code ATIVA}) e o Prestador permanece FREE.
 *
 * <p>A chamada ao gateway é um efeito externo irreversível (timeout de até alguns segundos) e por isso
 * nunca roda dentro de transação — segurar o advisory lock e uma conexão do pool durante uma chamada HTTP
 * teria o mesmo problema que o {@code PublicarAnuncioUseCase} já evita. O fluxo é em três passos:
 *
 * <ol>
 *   <li>{@link #reservar} — transação curta: trava {@link EscopoTrava#ASSINATURA_GOLD} (clique duplo
 *   concorrente entra em fila), valida plano e estado atual, escolhe o cartão (o {@code gatewayToken}
 *   enviado ou, sem ele, o {@link MeioPagamento} salvo), e grava {@code AssinaturaGold} +
 *   {@code Cobranca} ambas {@code PENDENTE}. O índice único em {@code usuario_id} é quem protege contra
 *   uma segunda tentativa depois que esta transação já comitou (e soltou o lock): o segundo clique
 *   encontra a linha {@code PENDENTE} e é recusado por {@link CobrancaEmAndamentoException}, sem chegar a
 *   chamar o gateway de novo;</li>
 *   <li>chamada ao {@link GatewayPagamento}, fora de qualquer transação. Gateway fora do ar sem ter
 *   recebido a cobrança: {@link #desfazerReserva} cancela a pendência numa transação curta e o Prestador
 *   pode tentar de novo;</li>
 *   <li>{@link #confirmar} — segunda transação curta: aprovado, ativa a assinatura, grava o recibo e
 *   publica o evento; recusado, cancela a pendência.</li>
 * </ol>
 *
 * <p>{@link PagamentoRecusadoException} só é lançada depois que a transação do passo 3 comitou: lançada
 * dentro do {@code transacao.execute}, ela desfaria o cancelamento e deixaria a assinatura presa em
 * {@code PENDENTE}.
 *
 * <p>Resultado incerto do gateway ({@link GatewayIndisponivelException#cobrancaPodeTerOcorrido()}: timeout
 * de leitura, 5xx) e falha entre o passo 2 e o 3 (o processo cai, por exemplo) deixam {@code AssinaturaGold}
 * e {@code Cobranca} em {@code PENDENTE}, porque o gateway pode ter cobrado — pendência conhecida, sem
 * reconciliação automática ainda (o webhook do Asaas só loga hoje; card de renovação ETI-85). Até
 * reconciliar, novas tentativas do mesmo usuário recebem {@link CobrancaEmAndamentoException}.
 */
@Service
public class AssinarGoldUseCase {

    private static final Logger log = LoggerFactory.getLogger(AssinarGoldUseCase.class);

    private final PlanoService planoService;
    private final AssinaturaGoldService assinaturaGoldService;
    private final MeioPagamentoService meioPagamentoService;
    private final CobrancaService cobrancaService;
    private final DocumentoFiscalService documentoFiscalService;
    private final GatewayPagamento gatewayPagamento;
    private final TravaTransacional travaTransacional;
    private final ApplicationEventPublisher eventos;
    private final TransactionOperations transacao;
    private final Clock relogio;

    public AssinarGoldUseCase(PlanoService planoService,
            AssinaturaGoldService assinaturaGoldService,
            MeioPagamentoService meioPagamentoService,
            CobrancaService cobrancaService,
            DocumentoFiscalService documentoFiscalService,
            GatewayPagamento gatewayPagamento,
            TravaTransacional travaTransacional,
            ApplicationEventPublisher eventos,
            TransactionOperations transacao,
            Clock relogio) {
        this.planoService = planoService;
        this.assinaturaGoldService = assinaturaGoldService;
        this.meioPagamentoService = meioPagamentoService;
        this.cobrancaService = cobrancaService;
        this.documentoFiscalService = documentoFiscalService;
        this.gatewayPagamento = gatewayPagamento;
        this.travaTransacional = travaTransacional;
        this.eventos = eventos;
        this.transacao = transacao;
        this.relogio = relogio;
    }

    public AssinaturaGold executar(UUID usuarioId, PapelUsuario papelAtivo, String codigoPlano, String gatewayToken) {
        ExigirPrestadorHelper.exigirPrestador(papelAtivo);

        Reserva reserva = transacao.execute(status -> reservar(usuarioId, codigoPlano, gatewayToken));

        ResultadoCobranca resultado;
        try {
            resultado = gatewayPagamento.cobrar(usuarioId, reserva.cartao().gatewayToken(), reserva.valorCentavos(),
                    reserva.moeda(), reserva.chaveIdempotencia());
        } catch (GatewayIndisponivelException e) {
            if (!e.cobrancaPodeTerOcorrido()) {
                desfazerReservaSemPerder(reserva, e);
            }
            throw e;
        }

        Optional<AssinaturaGold> ativada = transacao.execute(status -> confirmar(usuarioId, reserva, resultado));
        return ativada.orElseThrow(PagamentoRecusadoException::new);
    }

    private Reserva reservar(UUID usuarioId, String codigoPlano, String gatewayTokenInformado) {
        travaTransacional.travar(EscopoTrava.ASSINATURA_GOLD, usuarioId.toString());

        Plano plano = planoService.buscarAtivoPorCodigo(codigoPlano).orElseThrow(PlanoNaoEncontradoException::new);
        Optional<AssinaturaGold> existente = assinaturaGoldService.buscarPorUsuario(usuarioId);
        existente.ifPresent(AssinarGoldUseCase::exigirSemCobrancaEmAberto);

        CartaoEscolhido cartao = escolherCartao(usuarioId, gatewayTokenInformado);

        Instant inicio = relogio.instant();
        Instant fim = plano.fimDoCiclo(inicio);
        AssinaturaGold assinatura = existente
                .map(a -> {
                    a.reiniciarPendencia(plano.getId(), inicio, fim);
                    return a;
                })
                .orElseGet(() -> AssinaturaGold.nova(usuarioId, plano.getId(), inicio, fim));
        assinatura = assinaturaGoldService.salvar(assinatura);

        String chaveIdempotencia = UUID.randomUUID().toString();
        Cobranca cobranca = cobrancaService
                .salvar(Cobranca.pendente(assinatura.getId(), plano.getPrecoCentavos(), chaveIdempotencia));

        return new Reserva(assinatura.getId(), cobranca.getId(), plano.getNome(), plano.getPrecoCentavos(),
                plano.getMoeda(), fim, chaveIdempotencia, cartao);
    }

    /** O {@code gatewayToken} da requisição, se veio; senão o do {@link MeioPagamento} salvo; senão 422. */
    private CartaoEscolhido escolherCartao(UUID usuarioId, String gatewayTokenInformado) {
        if (gatewayTokenInformado != null && !gatewayTokenInformado.isBlank()) {
            return new CartaoEscolhido(gatewayTokenInformado, true);
        }
        return meioPagamentoService.buscarPorUsuario(usuarioId)
                .map(meio -> new CartaoEscolhido(meio.getGatewayToken(), false))
                .orElseThrow(CartaoNaoCadastradoException::new);
    }

    /**
     * Se o próprio desfazer falhar (banco fora, por exemplo), a pendência fica {@code PENDENTE} e a exceção
     * do gateway continua sendo a que sobe: a falha do desfazer vai junto como suprimida e no log.
     */
    private void desfazerReservaSemPerder(Reserva reserva, GatewayIndisponivelException erroGateway) {
        try {
            transacao.executeWithoutResult(status -> desfazerReserva(reserva));
        } catch (RuntimeException e) {
            log.error("não foi possível desfazer a reserva da assinatura {} depois de o gateway não cobrar",
                    reserva.assinaturaId(), e);
            erroGateway.addSuppressed(e);
        }
    }

    /** Gateway fora do ar antes de receber a cobrança: nada foi cobrado, a pendência vira {@code CANCELADA}. */
    private void desfazerReserva(Reserva reserva) {
        AssinaturaGold assinatura = assinaturaGoldService.buscarPorIdOuFalhar(reserva.assinaturaId());
        assinatura.cancelarPendencia();
        assinaturaGoldService.salvar(assinatura);

        Cobranca cobranca = cobrancaService.buscarPorIdOuFalhar(reserva.cobrancaId());
        cobranca.registrarFalha();
        cobrancaService.salvar(cobranca);
    }

    /**
     * Resolve a pendência. Recusado devolve vazio em vez de lançar {@link PagamentoRecusadoException} aqui
     * dentro: a exceção desfaria esta transação e, com ela, o cancelamento da pendência.
     */
    private Optional<AssinaturaGold> confirmar(UUID usuarioId, Reserva reserva, ResultadoCobranca resultado) {
        AssinaturaGold assinatura = assinaturaGoldService.buscarPorIdOuFalhar(reserva.assinaturaId());
        Cobranca cobranca = cobrancaService.buscarPorIdOuFalhar(reserva.cobrancaId());

        if (!resultado.aprovado()) {
            assinatura.cancelarPendencia();
            assinaturaGoldService.salvar(assinatura);
            cobranca.confirmarRecusada();
            cobrancaService.salvar(cobranca);
            return Optional.empty();
        }

        gravarCartaoNovo(usuarioId, reserva.cartao(), resultado);

        assinatura.confirmarAtiva();
        assinatura = assinaturaGoldService.salvar(assinatura);

        cobranca.confirmarAprovada(resultado.gatewayCobrancaId());
        cobranca = cobrancaService.salvar(cobranca);
        DocumentoFiscal recibo = documentoFiscalService.salvar(DocumentoFiscal.emitir(cobranca, relogio.instant()));

        eventos.publishEvent(new GoldAssinadoEvent(usuarioId, reserva.planoNome(), reserva.valorCentavos(),
                reserva.moeda(), reserva.fimCiclo(), recibo.getNumero()));
        return Optional.of(assinatura);
    }

    /**
     * Cartão salvo: o token já está no {@link MeioPagamento}, não regrava. Cartão novo só é gravado com
     * bandeira e últimos 4: o Asaas nem sempre devolve {@code creditCard} na cobrança, as duas colunas são
     * {@code NOT NULL} e o flush estouraria esta transação depois de o gateway ter cobrado, deixando a
     * assinatura {@code PENDENTE}. Sem eles, fica o que já estava salvo (no fluxo do
     * {@code POST /financeiro/gold/cartao}, o {@code TokenizarCartaoUseCase} já gravou esse mesmo token).
     */
    private void gravarCartaoNovo(UUID usuarioId, CartaoEscolhido cartao, ResultadoCobranca resultado) {
        if (!cartao.novo()) {
            return;
        }
        if (resultado.bandeira() == null || resultado.ultimos4() == null) {
            log.warn("cobrança GOLD aprovada sem bandeira/últimos 4 do cartão; meio de pagamento do usuário {} mantido",
                    usuarioId);
            return;
        }
        meioPagamentoService.salvarOuSubstituir(usuarioId, cartao.gatewayToken(), resultado.bandeira(),
                resultado.ultimos4());
    }

    private static void exigirSemCobrancaEmAberto(AssinaturaGold existente) {
        if (existente.estaAtiva()) {
            throw new AssinaturaJaAtivaException();
        }
        if (existente.estaPendente()) {
            throw new CobrancaEmAndamentoException();
        }
    }

    /** Dados da reserva (passo 1) que o passo 2 (gateway) e o passo 3 (confirmação) precisam. */
    private record Reserva(UUID assinaturaId, UUID cobrancaId, String planoNome, long valorCentavos, String moeda,
            Instant fimCiclo, String chaveIdempotencia, CartaoEscolhido cartao) {
    }

    /** {@code novo}: o token veio na requisição (e é gravado se aprovado), não do {@link MeioPagamento}. */
    private record CartaoEscolhido(String gatewayToken, boolean novo) {
    }
}
