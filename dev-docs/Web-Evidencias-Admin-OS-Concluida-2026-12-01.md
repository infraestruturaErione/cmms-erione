# Evidencias administrativas em OS concluida

Data: 2026-12-01

## Objetivo

Permitir que somente usuarios com `RoleCode.ADMIN` anexem evidencias fotograficas depois que uma ordem de servico estiver concluida. As imagens devem aparecer na galeria da OS e nos PDFs individual e em massa, sem reabrir ou alterar a execucao original.

## Regras funcionais

- O botao `Anexar fotos` aparece apenas em `Relato e Evidencias > Evidencias fotograficas` quando a OS esta concluida e o usuario possui exatamente o role `ADMIN`.
- `LIMITED_ADMIN`, tecnico e demais roles nao recebem o botao e tambem sao bloqueados no backend.
- Sao aceitas de 1 a 10 imagens por envio.
- A OS continua concluida. Executor, assinatura, check-in, check-out, data de conclusao e relato existente nao sao alterados.
- A galeria e atualizada logo apos a resposta da API, sem exigir recarregamento manual.
- As fotos seguem o mesmo coletor de evidencias usado pelos PDFs individual e em massa.

## Endpoint

`POST /files/upload/work-order/{workOrderId}/completed-evidence`

O endpoint multipart valida novamente no servidor:

1. usuario autenticado com role exato `ADMIN`;
2. permissao e licenca para criar arquivos;
3. OS existente, da mesma empresa e com status `COMPLETE`;
4. quantidade maxima de dez arquivos;
5. conteudo real de imagem, por assinatura binaria, antes do upload.

## Persistencia

Cada imagem e armazenada no MinIO no caminho padrao da empresa e registrada como `FileType.IMAGE`. Em seguida, o backend cria um relato fotografico reservado e associa as imagens a ele. Esse vinculo e o modelo nativo consumido pela galeria e pelo gerador compartilhado dos PDFs.

O relato automatico usa o marcador interno `[Relato em campo] Evidencia fotografica registrada.` e nao substitui nem duplica o texto do relato de execucao existente.

## Consistencia e rollback

A associacao ocorre com bloqueio da OS e uma segunda verificacao do status e do role. Se qualquer etapa posterior ao upload falhar, os registros de arquivo criados e os objetos correspondentes no MinIO sao removidos. Assim, uma falha nao deixa anexos orfaos nem um envio parcialmente associado.

## Interface

O frontend usa componentes MUI ja adotados pelo sistema:

- botao `outlined` com icone de imagem;
- dialogo com selecao multipla;
- miniaturas antes da confirmacao;
- remocao individual da selecao;
- indicador de progresso e bloqueio de fechamento durante o envio;
- aviso de que as imagens aparecerao nos relatorios individual e em massa.

## Validacao executada

- testes backend de autorizacao, status, tenant, tipo de arquivo, associacao e rollback;
- 27 testes backend focados aprovados;
- testes frontend do gate `ADMIN + COMPLETE` e do envio confirmado aprovados;
- build de producao do frontend aprovado;
- imagens Docker da API e do frontend reconstruidas;
- containers DEV de API e frontend recriados sem reiniciar PostgreSQL ou MinIO;
- API iniciou sem migrations pendentes;
- teste autenticado executado com administrador em uma OS sintetica concluida;
- galeria atualizada imediatamente de quatro para cinco evidencias, sem incluir a nova imagem em `Arquivos da OS`;
- registro `FileType.IMAGE`, vinculo em `comment_files` e objeto de 96 KiB no MinIO confirmados;
- PDF individual regenerado com nove evidencias no total, incluindo a nova imagem, sem repetir o relato sob as fotos;
- status, data de conclusao, executor e assinatura permaneceram inalterados.
