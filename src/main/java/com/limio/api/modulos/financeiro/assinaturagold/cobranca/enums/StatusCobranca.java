package com.limio.api.modulos.financeiro.assinaturagold.cobranca.enums;

/**
 * Estado de uma tentativa de cobrança no gateway. Nasce {@code PENDENTE} (reservada numa transação curta, antes da
 * chamada ao gateway — ver {@code AssinarGoldUseCase} e {@code RenovarGoldUseCase}) e vira {@code APROVADA} ou
 * {@code RECUSADA} na confirmação, numa segunda transação curta, ou pelo aviso do gateway (ETI-85).
 *
 * <p>{@code FALHOU}: o gateway não respondeu ou não processou a requisição. Na renovação (ETI-85), não conta como
 * tentativa recusada nem avisa o Prestador, e a renovação tenta de novo depois; como o gateway pode ter cobrado sem
 * responder, o aviso dele ainda resolve esta linha para {@code APROVADA} ou {@code RECUSADA}. Ao assinar (ETI-139),
 * só é gravado quando o gateway comprovadamente não recebeu a cobrança: a pendência é desfeita e o Prestador pode
 * tentar de novo.
 */
public enum StatusCobranca {
    PENDENTE,
    APROVADA,
    RECUSADA,
    FALHOU
}
