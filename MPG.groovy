pipeline {
    agent { label 'masterLin' }

    parameters {
        choice(
                name: 'ENVIRONMENT',
                choices: ['S1', 'S2',... ,],
                description: 'Выберите функциональную среду'
        )
        choice(name: 'SCENARIO', choices: ['start', 'stop', 'switchover', 'zabbix_suppress'], description: 'Выберите сценарий')
        choice(name: 'STOP_TYPE', choices: ['replica', 'standalone'], description: 'Тип остановки (только для stop)')
        string(name: 'SERVER_NAME', description: 'CI сервера (Имя или алиас для Zabbix)')
        string(name: 'DB_NAME', description: 'Имя базы данных (для start/stop)')
        string(name: 'CLUSTER_CI', defaultValue: '', description: 'CI кластера (для switchover)')
        choice(name: 'SUPPRESS_ACTION', choices: ['suppress', 'unsuppress'], description: 'Подавить или снять подавление событий Zabbix')
        string(name: 'SELF_PORTAL_ID', defaultValue: '', description: 'Уникальный ID задачи подавления (если пусто — генерируется)')
        string(name: 'PERIOD_MIN', defaultValue: '60', description: 'Длительность подавления в минутах (1–420, только для zabbix_suppress)')
    }

    stages {

        stage('Параметры') {
            steps {
                script {
                    echo "ENV=${params.ENVIRONMENT}, SCENARIO=${params.SCENARIO}, SERVER=${params.SERVER_NAME}, DB=${params.DB_NAME}"
                }
            }
        }

        stage('Получение токена и сертификатов') {
            steps {
                script {
                    catchError(buildResult: 'FAILURE', stageResult: 'FAILURE') {

                        def envConfig = [
                                'S1'        : [ns:'...', role_id:'...', secret_id:'...', tuz_path:'...',         cert_path:'A/...cert', key_path:'A/.../key', root_path:'A/.../root'],
                                'S2'     ...
                        ]

                        def selected = envConfig[params.ENVIRONMENT]
                        if (!selected) {
                            error "Неизвестная среда: ${params.ENVIRONMENT}"
                        }

                        def VAULT_URL = 'https://...'

                        // Логин в Vault
                        def loginCmd = """
                            curl -k -s -w '%{response_code}' -o login_response.txt \\
                            --request POST '${VAULT_URL}/v1/auth/approle/login' \\
                            --header 'X-Vault-Namespace: ${selected.ns}' \\
                            --data '{"role_id": "${selected.role_id}", "secret_id": "${selected.secret_id}"}'
                        """.stripIndent()

                        def loginStatus = sh(script: loginCmd, returnStdout: true).trim()
                        def loginBody   = readFile('login_response.txt')

                        if (loginStatus != "200") {
                            error "Ошибка аутентификации Vault (HTTP ${loginStatus})"
                        }

                        def loginJson  = readJSON text: loginBody
                        def vaultToken = loginJson.auth?.client_token
                        if (!vaultToken) {
                            error "Vault Token не найден в ответе"
                        }

                        // Функция чтения секрета
                        def getSecretValue = { String path, String what ->
                            def cmd = """
                                curl -k -s -w '%{response_code}' -o secret_temp.txt \\
                                --request GET '${VAULT_URL}/v1/${path}' \\
                                --header 'X-Vault-Token: ${vaultToken}' \\
                                --header 'X-Vault-Namespace: ${selected.ns}'
                            """.stripIndent()

                            def status = sh(script: cmd, returnStdout: true).trim()
                            def body   = readFile('secret_temp.txt')

                            if (status != "200") {
                                error "Ошибка доступа к секрету ${what} (${path}), HTTP ${status}"
                            }

                            def valJson = readJSON text: body

                            if (what == 'RLM_TOKEN') {
                                def v = valJson.data?.secretString
                                if (!v) {
                                    error "Секрет ${what} не содержит data.secretString"
                                }
                                return v.toString().trim()
                            }

                            def fieldName = (what == 'CERT' ? 'crt' :
                                    what == 'KEY'  ? 'key' :
                                            what == 'CA'   ? 'root' : null)

                            def v = fieldName ? valJson.data?."${fieldName}" : null
                            if (!v) {
                                error "Секрет ${what} не содержит data.${fieldName}"
                            }
                            return v.toString().trim()
                        }

                        // RLM token
                        def rawToken = getSecretValue(selected.tuz_path, "RLM_TOKEN")
                        def rlmToken = rawToken.replaceFirst(/^[Tt]oken\s+/, '').trim()
                        if (!rlmToken) {
                            error "RLM токен пустой после обработки"
                        }
                        writeFile file: 'rlm_token.txt', text: rlmToken

                        // CERT / KEY / CA
                        def certContent = getSecretValue(selected.cert_path, "CERT")
                        def keyContent  = getSecretValue(selected.key_path,  "KEY")
                        def caContent   = getSecretValue(selected.root_path, "CA")

                        writeFile file: 'client_cert.pem', text: certContent
                        writeFile file: 'client_key.pem',  text: keyContent
                        writeFile file: 'ca_cert.pem',     text: caContent

                        env.CERT_FILE = "${pwd()}/client_cert.pem"
                        env.KEY_FILE  = "${pwd()}/client_key.pem"
                        env.CA_FILE   = "${pwd()}/ca_cert.pem"

                        if (!fileExists(env.CERT_FILE) || !fileExists(env.KEY_FILE) || !fileExists(env.CA_FILE)) {
                            error "Не найдены один или несколько файлов CERT/KEY/CA"
                        }

                        echo "Секреты успешно получены"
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
                            if (!rlmToken) {
                                error "RLM токен пустой"
                            }

                            if (!env.CERT_FILE || !env.KEY_FILE || !env.CA_FILE) {
                                error "CERT/KEY/CA не инициализированы"
                            }

                            def scenario          = params.SCENARIO
                            def stopType          = params.STOP_TYPE
                            def serverName        = params.SERVER_NAME
                            def dbName            = params.DB_NAME
                            def clusterCi         = params.CLUSTER_CI
                            def suppressAction    = params.SUPPRESS_ACTION
                            def selfPortalIdParam = params.SELF_PORTAL_ID?.trim()
                            def periodMinParam    = params.PERIOD_MIN?.trim()
                            def selfPortalTag     = "a1"

                            def chars       = ('A'..'Z') + ('a'..'z') + ('0'..'9')
                            def random      = new Random()
                            def generatedId = (1..48).collect { chars[random.nextInt(chars.size())] }.join('')
                            def selfPortalId   = selfPortalIdParam ? selfPortalIdParam : generatedId

                            int suppressMinutes = (periodMinParam?.isInteger() ? periodMinParam.toInteger() : 60)
                            if (suppressMinutes < 1) suppressMinutes = 1
                            if (suppressMinutes > 420) suppressMinutes = 420

                            def now = new Date().format("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", TimeZone.getTimeZone('UTC'))

                            if ((scenario == 'start' || scenario == 'stop') && (!serverName?.trim() || !dbName?.trim())) {
                                error "Для start/stop нужны SERVER_NAME и DB_NAME"
                            }
                            if (scenario == 'switchover' && !clusterCi?.trim()) {
                                error "Для switchover нужен CLUSTER_CI"
                            }
                            if (scenario == 'zabbix_suppress' && !serverName?.trim()) {
                                error "Для zabbix_suppress нужен SERVER_NAME"
                            }

                            def payload
                            if (scenario == 'start' || scenario == 'stop') {
                                payload = [
                                        params : [
                                                skip_sm_conflicts: true,
                                                hosts            : [[fqdn: serverName]]
                                        ],
                                        start_at: "now",
                                        service : (scenario == 'start' ? "pangolin_start" : "pangolin_stop"),
                                        datetime: now,
                                        items   : [[
                                                           table_id          : "pangolinunique",
                                                           invsvm_ci_svm     : serverName,
                                                           invirpgse_ir_name : dbName
                                                   ]]
                                ]
                                if (scenario == 'stop') {
                                    payload.params.stop        = stopType
                                    payload.params.action_type = "stop_database"
                                    payload.params.confirm     = "true"
                                }
                                if (scenario == 'start') {
                                    payload.params.action_type = "start_database"
                                }
                            } else if (scenario == 'switchover') {
                                payload = [
                                        params  : [skip_sm_conflicts: true],
                                        start_at: "now",
                                        service : "pangolin_switchover",
                                        datetime: now,
                                        items   : [[
                                                           table_id             : "pangolindbclusters",
                                                           invcluster_ci_cluster: clusterCi
                                                   ]]
                                ]
                            } else if (scenario == 'zabbix_suppress') {
                                // Минимальный payload для UVS_ZABBIX_EVENT_SUPRESSOR
                                payload = [
                                        params : [
                                                periodInMin   : suppressMinutes,
                                                action        : suppressAction,
                                                selfPortalId  : selfPortalId,
                                                selfPortalTag : selfPortalTag
                                        ],
                                        start_at            : "now",
                                        service             : "UVS_ZABBIX_EVENT_SUPRESSOR",
                                        datetime            : now,
                                        skip_check_collisions: true,
                                        items               : [[
                                                                       table_id        : "zabbixeventsupression",
                                                                       invsvm_svm_name: serverName
                                                               ]]
                                ]
                            } else {
                                error "Неизвестный сценарий: ${scenario}"
                            }

                            def payloadStr = groovy.json.JsonOutput.toJson(payload)
                            echo "RLM payload:"
                            echo payloadStr

                            writeFile file: 'payload.json', text: payloadStr

                            def curlCmd = """
                                curl -s -w '%{http_code}' -o rlm_response.txt \\
                                -X POST "https://.../api/tasks.json" \\
                                -H "accept: application/json" \\
                                -H "Authorization: Token ${rlmToken}" \\
                                -H "Content-Type: application/json" \\
                                --data @payload.json \\
                                --cert   "${env.CERT_FILE}" \\
                                --key    "${env.KEY_FILE}" \\
                                --cacert "${env.CA_FILE}"
                            """.stripIndent()

                            def rcStr = sh(script: curlCmd, returnStdout: true).trim()
                            int rc = rcStr.isInteger() ? rcStr.toInteger() : 0
                            def respBody = readFile('rlm_response.txt')

                            echo "RLM HTTP status: ${rc}"
                            echo "RLM response (полностью):"
                            echo respBody

                            // Пытаемся вытащить id задачи, если ответ — JSON
                            try {
                                def json = readJSON text: respBody
                                def taskId = null

                                if (json.id) {
                                    taskId = json.id
                                } else if (json.items instanceof List && json.items && json.items[0].task_id) {
                                    taskId = json.items[0].task_id
                                }

                                if (taskId) {
                                    echo "RLM task id: ${taskId}"
                                } else {
                                    echo "RLM task id не найден в ответе"
                                }
                            } catch (e) {
                                echo "Не удалось распарсить JSON ответа RLM: ${e.message}"
                            }

                            // 5xx считаем фатальной ошибкой, 4xx пока не валим
                            if (rc >= 500) {
                                error "RLM вернул серверную ошибку ${rc}"
                            }

                        } finally {
                            sh 'rm -f rlm_token.txt payload.json client_cert.pem client_key.pem ca_cert.pem || true'
                            env.CERT_FILE = null
                            env.KEY_FILE  = null
                            env.CA_FILE   = null
                        }
                    }
                }
            }
        }
    }
}
