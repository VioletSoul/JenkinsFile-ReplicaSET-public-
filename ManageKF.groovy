pipeline {
    agent {
        label 'masterLin'
    }

    options {
        timestamps()
        disableConcurrentBuilds()
        ansiColor('xterm')
    }

    parameters {
        choice(
                name: 'SUBSYSTEM',
                choices: ['S1', 'S2', ...],
                description: 'Выберите функциональную подсистему'
        )

        choice(
                name: 'ENV_TYPE',
                choices: ['TEST', 'PROM'],
                description: 'Выберите среду (полигон)'
        )

        choice(
                name: 'KAFKA_ACTION',
                choices: ['restart', 'start', 'stop', 'disable', 'enable'],
                description: 'Действие над Kafka (kafka_action)'
        )

        choice(
                name: 'KAFKA_RESTART_SCOPE',
                choices: ['zookeeper-kafka', 'Zookeeper', 'kafka', 'crx-ui', 'schema-registry', 'crx-ui-schema-registry'],
                description: 'Область рестарта Kafka (kafka_restart_scope)'
        )

        string(
                name: 'SERVER_NAME',
                defaultValue: '',
                description: 'Имя или CI сервера Kafka (invsvm_ci_svm)'
        )

        string(
                name: 'ZNO_NUMBER',
                defaultValue: '',
                description: 'Номер ЗНО (zno_number)'
        )

        booleanParam(
                name: 'DEBUG_MODE',
                defaultValue: true,
                description: 'Расширенный дебаг-лог'
        )
    }

    environment {
        VAULT_URL = 'https://...'
        RLM_URL   = 'https://.../api/tasks.json'
    }

    stages {
        stage('Проверка параметров') {
            steps {
                script {
                    echo "=== DEBUG: Start parameter validation ==="
                    echo "Build URL: ${env.BUILD_URL}"
                    echo "Job name: ${env.JOB_NAME}"
                    echo "Build number: ${env.BUILD_NUMBER}"
                    echo "Node name: ${env.NODE_NAME}"
                    echo "Workspace: ${env.WORKSPACE}"

                    echo "Input parameters:"
                    echo "SUBSYSTEM=${params.SUBSYSTEM}"
                    echo "ENV_TYPE=${params.ENV_TYPE}"
                    echo "KAFKA_ACTION=${params.KAFKA_ACTION}"
                    echo "KAFKA_RESTART_SCOPE=${params.KAFKA_RESTART_SCOPE}"
                    echo "SERVER_NAME=${params.SERVER_NAME}"
                    echo "ZNO_NUMBER=${params.ZNO_NUMBER}"
                    echo "DEBUG_MODE=${params.DEBUG_MODE}"

                    if (!params.SERVER_NAME?.trim()) {
                        error "Параметр SERVER_NAME пустой"
                    }

                    if (!params.ENV_TYPE?.trim()) {
                        error "Параметр ENV_TYPE пустой"
                    }

                    if (!params.KAFKA_ACTION?.trim()) {
                        error "Параметр KAFKA_ACTION пустой"
                    }

                    if (!params.KAFKA_RESTART_SCOPE?.trim()) {
                        error "Параметр KAFKA_RESTART_SCOPE пустой"
                    }

                    echo "=== DEBUG: Parameter validation passed ==="
                }
            }
        }

        stage('Получение токена из секмана') {
            steps {
                script {
                    catchError(buildResult: 'FAILURE', stageResult: 'FAILURE') {
                        def envConfig = [
                                'S1': [
                                        ns: '...',
                                        role_id: '...',
                                        secret_id: '...',
                                        tuz_path: '...'
                                ],
                                ...
                        ]

                        def selected = envConfig[params.SUBSYSTEM]
                        if (!selected) {
                            error "Неизвестная подсистема: ${params.SUBSYSTEM}"
                        }

                        echo "=== DEBUG: Vault config selected ==="
                        echo "Selected subsystem: ${params.SUBSYSTEM}"
                        echo "Vault namespace: ${selected.ns}"
                        echo "Vault path: ${selected.tuz_path}"
                        echo "Vault URL: ${env.VAULT_URL}"
                        echo "Role ID present: ${selected.role_id ? 'yes' : 'no'}"
                        echo "Secret ID present: ${selected.secret_id ? 'yes' : 'no'}"

                        sh "rm -f login_response.txt secret_response.txt rlm_token.txt || true"

                        def loginPayload = """{"role_id":"${selected.role_id}","secret_id":"${selected.secret_id}"}"""
                        if (params.DEBUG_MODE) {
                            echo "DEBUG login payload length: ${loginPayload.length()}"
                            echo "DEBUG login payload preview: {\"role_id\":\"***\",\"secret_id\":\"***\"}"
                        }

                        writeFile file: 'vault_login_payload.json', text: loginPayload

                        def loginCmd = """
                            curl -k -sS -o login_response.txt -w '%{http_code}' \\
                              --request POST '${env.VAULT_URL}/v1/auth/approle/login' \\
                              --header 'X-Vault-Namespace: ${selected.ns}' \\
                              --header 'Content-Type: application/json' \\
                              --data @vault_login_payload.json
                        """.stripIndent().trim()

                        echo "=== DEBUG: Vault login request ==="
                        echo "Login URL: ${env.VAULT_URL}/v1/auth/approle/login"
                        echo "Login namespace: ${selected.ns}"

                        def loginStatus = sh(script: loginCmd, returnStdout: true).trim()
                        def loginBody = fileExists('login_response.txt') ? readFile('login_response.txt') : ''

                        echo "Login Status: ${loginStatus}"
                        echo "Login response length: ${loginBody.length()}"
                        echo "Login Body: [MASKED]"

                        if (params.DEBUG_MODE && loginBody) {
                            echo "DEBUG login body first 300 chars: ${loginBody.take(300)}"
                        }

                        if (loginStatus != "200") {
                            error "Ошибка аутентификации в Vault. Status: ${loginStatus}"
                        }

                        def loginJson
                        try {
                            loginJson = readJSON text: loginBody
                        } catch (Exception ex) {
                            error "Не удалось распарсить login_response.txt как JSON: ${ex.message}"
                        }

                        def vaultToken = loginJson.auth?.client_token
                        if (!vaultToken) {
                            error "Vault Token не найден в ответе login_response.txt"
                        }

                        echo "Vault Token получен"
                        echo "Vault token length: ${vaultToken.length()}"

                        def secretCmd = """
                            curl -k -sS -o secret_response.txt -w '%{http_code}' \\
                              --request GET '${env.VAULT_URL}/v1/${selected.tuz_path}' \\
                              --header 'X-Vault-Token: ${vaultToken}' \\
                              --header 'X-Vault-Namespace: ${selected.ns}'
                        """.stripIndent().trim()

                        echo "=== DEBUG: Vault secret request ==="
                        echo "Secret URL: ${env.VAULT_URL}/v1/${selected.tuz_path}"
                        echo "Secret namespace: ${selected.ns}"

                        def secretStatus = sh(script: secretCmd, returnStdout: true).trim()
                        def secretBody = fileExists('secret_response.txt') ? readFile('secret_response.txt') : ''

                        echo "Secret Status: ${secretStatus}"
                        echo "Secret response length: ${secretBody.length()}"
                        echo "Secret Body: [MASKED]"

                        if (params.DEBUG_MODE && secretBody) {
                            echo "DEBUG secret body first 300 chars: ${secretBody.take(300)}"
                        }

                        if (secretStatus != "200") {
                            error "Ошибка доступа к секрету. Status: ${secretStatus}"
                        }

                        def secretJson
                        try {
                            secretJson = readJSON text: secretBody
                        } catch (Exception ex) {
                            error "Не удалось распарсить secret_response.txt как JSON: ${ex.message}"
                        }

                        def rlmToken = secretJson.data?.secretString
                        if (!rlmToken) {
                            error "Токен не найден в секрете"
                        }

                        rlmToken = rlmToken.replaceFirst(/^Token\\s+/, '').trim()

                        if (!rlmToken) {
                            error "RLM token пустой после очистки префикса Token"
                        }

                        echo "Токен RLM успешно получен"
                        echo "RLM token length: ${rlmToken.length()}"
                        if (params.DEBUG_MODE) {
                            echo "RLM token prefix preview: ${rlmToken.take(8)}***"
                        }

                        writeFile file: 'rlm_token.txt', text: rlmToken
                        sh "test -s rlm_token.txt"
                        echo "=== DEBUG: rlm_token.txt created successfully ==="
                    }
                }
            }
        }

        stage('Вызов RLM') {
            steps {
                script {
                    catchError(buildResult: 'FAILURE', stageResult: 'FAILURE') {
                        try {
                            if (!fileExists('rlm_token.txt')) {
                                error "Файл rlm_token.txt не найден"
                            }

                            def rlmToken = readFile('rlm_token.txt').trim()
                            if (!rlmToken) {
                                error "Файл rlm_token.txt пустой"
                            }

                            def now = new Date().format("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", TimeZone.getTimeZone('UTC'))

                            def paramsBlock = [
                                    env_type: params.ENV_TYPE,
                                    kafka_action: params.KAFKA_ACTION,
                                    kafka_restart_scope: params.KAFKA_RESTART_SCOPE,
                                    zno_number: params.ZNO_NUMBER ?: ""
                            ]

                            def itemBlock = [
                                    table_id: "kafka",
                                    invsvm_ci_svm: params.SERVER_NAME
                            ]

                            def payload = [
                                    params: paramsBlock,
                                    start_at: "now",
                                    service: "restartKAFKA",
                                    datetime: now,
                                    items: [itemBlock]
                            ]

                            def payloadStr = groovy.json.JsonOutput.prettyPrint(
                                    groovy.json.JsonOutput.toJson(payload)
                            )

                            echo "=== DEBUG: RLM request preparation ==="
                            echo "RLM URL: ${env.RLM_URL}"
                            echo "Payload datetime: ${now}"
                            echo "Payload length: ${payloadStr.length()}"
                            echo "Payload SHA-like preview not available, raw payload below:"
                            echo "Сформированный JSON payload:"
                            echo payloadStr

                            writeFile file: 'rlm_payload.json', text: payloadStr
                            sh "test -s rlm_payload.json"

                            if (params.DEBUG_MODE) {
                                sh """
                                    echo '=== DEBUG: payload file info ==='
                                    ls -l rlm_payload.json
                                    echo '=== DEBUG: first 50 lines of payload ==='
                                    sed -n '1,50p' rlm_payload.json
                                """
                            }

                            def curlCmd = """
                                curl -k -sS -D rlm_headers.txt -o rlm_response.json -w '%{http_code}' \\
                                  -X POST '${env.RLM_URL}' \\
                                  -H 'accept: application/json' \\
                                  -H 'Authorization: Token ${rlmToken}' \\
                                  -H 'Content-Type: application/json' \\
                                  --data @rlm_payload.json
                            """.stripIndent().trim()

                            echo "=== DEBUG: curl command prepared ==="
                            echo curlCmd.replace(rlmToken, '***MASKED_RLM_TOKEN***')

                            def httpCode = sh(script: curlCmd, returnStdout: true).trim()

                            echo "HTTP code from RLM: ${httpCode}"

                            def responseHeaders = fileExists('rlm_headers.txt') ? readFile('rlm_headers.txt') : ''
                            def responseBody = fileExists('rlm_response.json') ? readFile('rlm_response.json') : ''

                            echo "=== DEBUG: RLM response diagnostics ==="
                            echo "Headers length: ${responseHeaders.length()}"
                            echo "Body length: ${responseBody.length()}"

                            echo "RLM response headers:"
                            echo responseHeaders ?: "<empty headers>"

                            echo "Ответ от RLM:"
                            echo responseBody ?: "<empty body>"

                            if (params.DEBUG_MODE) {
                                sh """
                                    echo '=== DEBUG: workspace files after RLM call ==='
                                    ls -la
                                """
                            }

                            if (!(httpCode in ['200', '201', '202', '204'])) {
                                error "RLM вернул неуспешный HTTP код: ${httpCode}"
                            }

                            if (responseBody?.trim()) {
                                try {
                                    def parsed = readJSON text: responseBody
                                    echo "RLM response parsed as JSON successfully"

                                    if (params.DEBUG_MODE) {
                                        echo "DEBUG parsed response keys: ${parsed instanceof Map ? parsed.keySet().join(', ') : 'response is not a map'}"
                                    }
                                } catch (Exception ex) {
                                    echo "Ответ RLM не JSON или не распарсился: ${ex.message}"
                                }
                            } else {
                                echo "RLM вернул пустое тело ответа"
                            }

                            echo "=== DEBUG: RLM stage completed successfully ==="

                        } catch (Exception ex) {
                            echo "=== DEBUG: Exception in RLM stage ==="
                            echo "Exception class: ${ex.getClass().getName()}"
                            echo "Exception message: ${ex.getMessage()}"

                            sh """
                                echo '=== DEBUG: diagnostic files state on failure ==='
                                ls -la || true
                                echo '--- rlm_headers.txt ---'
                                cat rlm_headers.txt 2>/dev/null || true
                                echo '--- rlm_response.json ---'
                                cat rlm_response.json 2>/dev/null || true
                                echo '--- rlm_payload.json ---'
                                cat rlm_payload.json 2>/dev/null || true
                            """

                            throw ex
                        } finally {
                            echo "=== DEBUG: cleanup started ==="
                            sh """
                                rm -f rlm_token.txt rlm_payload.json rlm_response.json rlm_headers.txt login_response.txt secret_response.txt vault_login_payload.json || true
                            """
                            echo "=== DEBUG: cleanup finished ==="
                        }
                    }
                }
            }
        }
    }

    post {
        always {
            echo "=== POST: build finished ==="
            echo "Final build result: ${currentBuild.currentResult}"
            sh """
                echo '=== POST: final workspace state ==='
                ls -la || true
            """
        }
        success {
            echo "Pipeline completed successfully"
        }
        failure {
            echo "Pipeline failed"
        }
        aborted {
            echo "Pipeline aborted"
        }
    }
}
