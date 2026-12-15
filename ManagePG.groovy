pipeline {
    agent any
    parameters {
        choice(
                name: 'ENVIRONMENT',
                choices: ['S1', 'S2', 'S3', 'S4', 'S5', 'S6','S7'],
                description: 'Выберите функциональную среду'
        )
        choice(
                name: 'SCENARIO',
                choices: ['start', 'stop', 'switchover', 'zabbix_suppress'],
                description: 'Выберите сценарий'
        )
        choice(
                name: 'STOP_TYPE',
                choices: ['replica', 'standalone'],
                description: 'Тип остановки (только для stop)'
        )
        string(
                name: 'SERVER_NAME',
                description: 'CI сервера (Имя или Алиас для Zabbix)'
        )
        string(
                name: 'DB_NAME',
                description: 'Имя базы данных (для start/stop)'
        )
        string(
                name: 'CLUSTER_CI',
                defaultValue: '',
                description: 'CI кластера (для switchover)'
        )
        choice(
                name: 'SUPPRESS_ACTION',
                choices: ['suppress', 'unsuppress'],
                description: 'Подавить или снять подавление событий Zabbix'
        )
        string(
                name: 'SELF_PORTAL_ID',
                defaultValue: '',
                description: 'Уникальный ID задачи подавления (опционально, если пусто — будет сгенерирован автоматически)'
        )
        string(
                name: 'PERIOD_MIN',
                defaultValue: '60',
                description: 'Длительность подавления в минутах (целое число, только для zabbix_suppress)'
        )
    }
    stages {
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

                        def selected = envConfig[params.ENVIRONMENT]
                        if (!selected) error "Неизвестная среда: ${params.ENVIRONMENT}"
                        def VAULT_URL = 'https://...'

                        def loginCmd = """
                            curl -k -s -w '%{response_code}' -o login_response.txt \
                            --request POST '${VAULT_URL}/v1/auth/approle/login' \
                            --header 'X-Vault-Namespace: ${selected.ns}' \
                            --data '{"role_id": "${selected.role_id}", "secret_id": "${selected.secret_id}"}'
                        """
                        def loginStatus = sh(script: loginCmd, returnStdout: true).trim()
                        def loginBody = readFile('login_response.txt')

                        echo "Login Status: ${loginStatus}"
                        echo "Login Body: [MASKED]"

                        if (loginStatus != "200") error "Ошибка аутентификации. Status: ${loginStatus}"

                        def loginJson = readJSON text: loginBody
                        def vaultToken = loginJson.auth?.client_token
                        if (!vaultToken) error "Vault Token не найден"

                        def secretCmd = """
                            curl -k -s -w '%{response_code}' -o secret_response.txt \
                            --request GET '${VAULT_URL}/v1/${selected.tuz_path}' \
                            --header 'X-Vault-Token: ${vaultToken}' \
                            --header 'X-Vault-Namespace: ${selected.ns}'
                        """
                        def secretStatus = sh(script: secretCmd, returnStdout: true).trim()
                        def secretBody = readFile('secret_response.txt')

                        echo "Secret Status: ${secretStatus}"
                        echo "Secret Body: [MASKED]"

                        if (secretStatus != "200") error "Ошибка доступа к секрету. Status: ${secretStatus}"

                        def secretJson = readJSON text: secretBody
                        def rlmToken = secretJson.data?.secretString
                        if (!rlmToken) error "Токен не найден в ответе: [MASKED]"
                        rlmToken = rlmToken.replaceFirst(/^Token\s+/, '')

                        echo "Токен RLM успешно получен!"

                        writeFile file: 'rlm_token.txt', text: rlmToken
                    }
                }
            }
        }
        stage('Вызов RLM') {
            steps {
                script {
                    catchError(buildResult: 'FAILURE', stageResult: 'FAILURE') {
                        try {
                            def rlmToken = readFile('rlm_token.txt').trim()

                            if ((params.SCENARIO == 'start' || params.SCENARIO == 'stop') && (!params.SERVER_NAME?.trim() || !params.DB_NAME?.trim())) {
                                error "Для сценариев start/stop необходимо заполнить SERVER_NAME и DB_NAME"
                            }
                            if (params.SCENARIO == 'switchover' && !params.CLUSTER_CI?.trim()) {
                                error "Для сценария switchover необходимо заполнить CLUSTER_CI"
                            }
                            if (params.SCENARIO == 'zabbix_suppress' && !params.SERVER_NAME?.trim()) {
                                error "Для сценария zabbix_suppress необходимо заполнить SERVER_NAME"
                            }

                            def scenario = params.SCENARIO
                            def stopType = params.STOP_TYPE
                            def serverName = params.SERVER_NAME
                            def dbName = params.DB_NAME
                            def clusterCi = params.CLUSTER_CI
                            def suppressAction = params.SUPPRESS_ACTION
                            def selfPortalIdParam = params.SELF_PORTAL_ID?.trim()
                            def periodMinParam = params.PERIOD_MIN?.trim()
                            def selfPortalTag = "a1"

                            def chars = ('A'..'Z') + ('a'..'z') + ('0'..'9')
                            def random = new Random()
                            def generatedId = (1..48).collect { chars[random.nextInt(chars.size())] }.join('')
                            def selfPortalId = selfPortalIdParam ? selfPortalIdParam : generatedId

                            def suppressMinutes = (periodMinParam?.isInteger() ? periodMinParam.toInteger() : 60)

                            def now = new Date().format("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", TimeZone.getTimeZone('UTC'))

                            def payload
                            if (scenario == "start" || scenario == "stop") {
                                payload = [
                                        params: [
                                                skip_sm_conflicts: true,
                                                hosts: [
                                                        [ fqdn: serverName ]
                                                ]
                                        ],
                                        start_at: "now",
                                        service: scenario == "start" ? "pangolin_start" : "pangolin_stop",
                                        datetime: now,
                                        items: [
                                                [
                                                        table_id: "pangolinunique",
                                                        invsvm_ci_svm: serverName,
                                                        invirpgse_ir_name: dbName
                                                ]
                                        ]
                                ]
                                if (scenario == "stop") {
                                    payload.params.stop = stopType
                                    payload.params.action_type = "stop_database"
                                }
                                if (scenario == "start") {
                                    payload.params.action_type = "start_database"
                                }
                            } else if (scenario == "switchover") {
                                payload = [
                                        params: [
                                                skip_sm_conflicts: true
                                        ],
                                        start_at: "now",
                                        service: "pangolin_switchover",
                                        datetime: now,
                                        items: [
                                                [
                                                        table_id: "pangolindbclusters",
                                                        invcluster_ci_cluster: clusterCi
                                                ]
                                        ]
                                ]
                            } else if (scenario == "zabbix_suppress") {
                                def paramsBlock = [
                                        action: suppressAction,
                                        selfPortalId: selfPortalId,
                                        selfPortalTag: selfPortalTag,
                                        periodInMin: suppressMinutes
                                ]
                                payload = [
                                        params: paramsBlock,
                                        start_at: "now",
                                        service: "UVS_ZABBIX_EVENT_SUPRESSOR",
                                        datetime: now,
                                        skip_check_collisions: true,
                                        items: [
                                                [
                                                        table_id: "zabbixeventsupression",
                                                        invsvm_svm_name: serverName
                                                ]
                                        ]
                                ]
                                echo "Сгенерированный selfPortalId (если не был введён): ${selfPortalId}"
                            } else {
                                error "Неизвестный сценарий: ${scenario}"
                            }

                            def payloadStr = groovy.json.JsonOutput.prettyPrint(groovy.json.JsonOutput.toJson(payload))
                            echo "Сформированный JSON payload:"
                            echo payloadStr

                            def curlCmd = """
                            curl -v -X POST "https://.../api/tasks.json" \
                            -H "accept: application/json" \
                            -H "Authorization: Token ${rlmToken}" \
                            -H "Content-Type: application/json" \
                            -d '${payloadStr}'
                            """

                            def maskedCurlCmd = curlCmd.replace(rlmToken, '[MASKED]')
                            echo "Команда curl:"
                            echo maskedCurlCmd

                            def result = sh(script: curlCmd, returnStdout: true).trim()
                            echo "Ответ от RLM:"
                            echo result

                        } finally {
                            sh 'rm -f rlm_token.txt || true'
                        }
                    }
                }
            }
        }
    }
}