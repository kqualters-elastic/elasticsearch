/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
lexer grammar Traverse;

//
// | TRAVERSE source -> target
//     STARTING WHERE <expr>
//     MAX_DEPTH <n>
//     EMIT depth, path
//
// In development behind `isDevVersion()`.
//
DEV_TRAVERSE : {this.isDevVersion()}? 'traverse' -> pushMode(TRAVERSE_MODE);

mode TRAVERSE_MODE;

TRAVERSE_PIPE : PIPE -> type(PIPE), popMode;
// explicit popMode of RP to allow TRAVERSE in FORK branches
TRAVERSE_RP : RP -> type(RP), popMode, popMode;

// Keywords specific to TRAVERSE.
TRAVERSE_STARTING : 'starting';
TRAVERSE_MAX_DEPTH : 'max_depth';
TRAVERSE_EMIT : 'emit';

// The `->` edge operator. Reused from expression mode would collide with comparison operators,
// so we declare it here as a literal token.
TRAVERSE_ARROW : '->';

// STARTING WHERE ... drops into a special mode that handles expression tokens while keeping
// TRAVERSE_MODE on the stack so that MAX_DEPTH / EMIT / STARTING are still recognised afterward.
TRAVERSE_WHERE : WHERE -> type(WHERE), pushMode(TRAVERSE_EXPR_MODE);

TRAVERSE_COMMA : COMMA -> type(COMMA);
TRAVERSE_DOT : DOT -> type(DOT);
TRAVERSE_OPENING_BRACKET : OPENING_BRACKET -> type(OPENING_BRACKET);
TRAVERSE_CLOSING_BRACKET : CLOSING_BRACKET -> type(CLOSING_BRACKET);

TRAVERSE_PARAM : PARAM -> type(PARAM);
TRAVERSE_NAMED_OR_POSITIONAL_PARAM : NAMED_OR_POSITIONAL_PARAM -> type(NAMED_OR_POSITIONAL_PARAM);
TRAVERSE_DOUBLE_PARAMS : DOUBLE_PARAMS -> type(DOUBLE_PARAMS);
TRAVERSE_NAMED_OR_POSITIONAL_DOUBLE_PARAMS : NAMED_OR_POSITIONAL_DOUBLE_PARAMS -> type(NAMED_OR_POSITIONAL_DOUBLE_PARAMS);

TRAVERSE_INTEGER_LITERAL : INTEGER_LITERAL -> type(INTEGER_LITERAL);

TRAVERSE_QUOTED_IDENTIFIER : QUOTED_IDENTIFIER -> type(QUOTED_IDENTIFIER);
TRAVERSE_UNQUOTED_IDENTIFIER : UNQUOTED_IDENTIFIER -> type(UNQUOTED_IDENTIFIER);

TRAVERSE_LINE_COMMENT : LINE_COMMENT -> channel(HIDDEN);
TRAVERSE_MULTILINE_COMMENT : MULTILINE_COMMENT -> channel(HIDDEN);
TRAVERSE_WS : WS -> channel(HIDDEN);

// ──────────────────────────────────────────────────────────────────────────────
// TRAVERSE_EXPR_MODE – lexes the boolean expression after STARTING WHERE.
//
// TRAVERSE_MODE stays on the mode stack beneath this mode.  When a TRAVERSE
// option keyword (starting / max_depth / emit) is seen it is returned as the
// matching TRAVERSE_* token type and this mode is popped, leaving us back in
// TRAVERSE_MODE to continue parsing the remaining traverseCommandOption(s).
//
// All tokens valid in EXPRESSION_MODE are forwarded here so that arbitrary
// boolean expressions work as seed filters.
// ──────────────────────────────────────────────────────────────────────────────
mode TRAVERSE_EXPR_MODE;

// TRAVERSE terminators – pop TRAVERSE_EXPR_MODE, land back in TRAVERSE_MODE.
TEXPR_STARTING  : 'starting'  -> type(TRAVERSE_STARTING),  popMode;
TEXPR_MAX_DEPTH : 'max_depth' -> type(TRAVERSE_MAX_DEPTH), popMode;
TEXPR_EMIT      : 'emit'      -> type(TRAVERSE_EMIT),      popMode;

// '|' ends both the seed expression AND the whole TRAVERSE command.
TEXPR_PIPE : PIPE -> type(PIPE), popMode, popMode;

// ')' for FORK/EXPLAIN contexts: pops TRAVERSE_EXPR_MODE + TRAVERSE_MODE +
// the DEFAULT_MODE that FORK_LP / EXPLAIN_LP pushed.
TEXPR_RP : RP -> type(RP), popMode, popMode, popMode;

// '(' in an expression pushes two EXPRESSION_MODE levels (same as LP in EXPRESSION_MODE).
TEXPR_LP : LP -> type(LP), pushMode(EXPRESSION_MODE), pushMode(EXPRESSION_MODE);

// '[...]' pushes two EXPRESSION_MODE levels (same as OPENING_BRACKET in EXPRESSION_MODE).
TEXPR_OPENING_BRACKET : OPENING_BRACKET -> type(OPENING_BRACKET), pushMode(EXPRESSION_MODE), pushMode(EXPRESSION_MODE);
TEXPR_CLOSING_BRACKET : CLOSING_BRACKET -> type(CLOSING_BRACKET), popMode, popMode;

// Literals
TEXPR_QUOTED_STRING   : QUOTED_STRING   -> type(QUOTED_STRING);
TEXPR_DECIMAL_LITERAL : DECIMAL_LITERAL -> type(DECIMAL_LITERAL);
TEXPR_INTEGER_LITERAL : INTEGER_LITERAL -> type(INTEGER_LITERAL);

// Keywords usable inside expressions
TEXPR_AND     : AND     -> type(AND);
TEXPR_ASC     : ASC     -> type(ASC);
TEXPR_ASSIGN  : ASSIGN  -> type(ASSIGN);
TEXPR_BY      : BY      -> type(BY);
TEXPR_CAST_OP : CAST_OP -> type(CAST_OP);
TEXPR_COLON   : COLON   -> type(COLON);
TEXPR_SEMICOLON : SEMICOLON -> type(SEMICOLON);
TEXPR_COMMA   : COMMA   -> type(COMMA);
TEXPR_DESC    : DESC    -> type(DESC);
TEXPR_DOT     : DOT     -> type(DOT);
TEXPR_FALSE   : FALSE   -> type(FALSE);
TEXPR_FIRST   : FIRST   -> type(FIRST);
TEXPR_IN      : IN      -> type(IN);
TEXPR_IS      : IS      -> type(IS);
TEXPR_LAST    : LAST    -> type(LAST);
TEXPR_LIKE    : LIKE    -> type(LIKE);
TEXPR_NOT     : NOT     -> type(NOT);
TEXPR_NULL    : NULL    -> type(NULL);
TEXPR_NULLS   : NULLS   -> type(NULLS);
TEXPR_ON      : ON      -> type(ON);
TEXPR_OR      : OR      -> type(OR);
TEXPR_PARAM   : PARAM   -> type(PARAM);
TEXPR_RLIKE   : RLIKE   -> type(RLIKE);
TEXPR_TRUE    : TRUE    -> type(TRUE);
TEXPR_WITH    : WITH    -> type(WITH);

// Comparison and arithmetic operators
TEXPR_EQ      : EQ      -> type(EQ);
TEXPR_CIEQ    : CIEQ    -> type(CIEQ);
TEXPR_NEQ     : NEQ     -> type(NEQ);
TEXPR_LT      : LT      -> type(LT);
TEXPR_LTE     : LTE     -> type(LTE);
TEXPR_GT      : GT      -> type(GT);
TEXPR_GTE     : GTE     -> type(GTE);
TEXPR_PLUS    : PLUS    -> type(PLUS);
TEXPR_MINUS   : MINUS   -> type(MINUS);
TEXPR_ASTERISK : ASTERISK -> type(ASTERISK);
TEXPR_SLASH   : SLASH   -> type(SLASH);
TEXPR_PERCENT : PERCENT -> type(PERCENT);

// Braces (template strings / format expressions)
TEXPR_LEFT_BRACES  : LEFT_BRACES  -> type(LEFT_BRACES);
TEXPR_RIGHT_BRACES : RIGHT_BRACES -> type(RIGHT_BRACES);

// Parameters
TEXPR_DOUBLE_PARAMS : DOUBLE_PARAMS -> type(DOUBLE_PARAMS);
TEXPR_NAMED_OR_POSITIONAL_DOUBLE_PARAMS : NAMED_OR_POSITIONAL_DOUBLE_PARAMS -> type(NAMED_OR_POSITIONAL_DOUBLE_PARAMS);
TEXPR_NAMED_OR_POSITIONAL_PARAM : NAMED_OR_POSITIONAL_PARAM -> type(NAMED_OR_POSITIONAL_PARAM);

// Nested WHERE (e.g. subqueries inside the seed expression)
TEXPR_WHERE : WHERE -> type(WHERE);

// Identifiers
TEXPR_QUOTED_IDENTIFIER   : QUOTED_IDENTIFIER   -> type(QUOTED_IDENTIFIER);
TEXPR_UNQUOTED_IDENTIFIER : UNQUOTED_IDENTIFIER -> type(UNQUOTED_IDENTIFIER);

// Whitespace and comments
TEXPR_LINE_COMMENT      : LINE_COMMENT      -> channel(HIDDEN);
TEXPR_MULTILINE_COMMENT : MULTILINE_COMMENT -> channel(HIDDEN);
TEXPR_WS                : WS               -> channel(HIDDEN);
